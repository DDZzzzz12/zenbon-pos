package org.example.project.features.statistics

import io.ktor.client.request.bearerAuth
import io.ktor.client.request.post
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpStatusCode
import kotlinx.datetime.DateTimeUnit
import kotlinx.datetime.atTime
import kotlinx.datetime.minus
import kotlinx.datetime.plus
import org.example.project.core.domain.enums.bill.TipRecipient
import org.example.project.core.domain.enums.salesinvoice.RevenueOrigin
import org.example.project.core.domain.enums.salesinvoice.SalesInvoiceStatus
import org.example.project.testutils.TestAuthHelper
import org.example.project.testutils.seed.TestDbScope
import org.example.project.testutils.seed.fiscal.billRow
import org.example.project.testutils.seed.fiscal.paymentRow
import org.example.project.testutils.seed.invoicing.deviceTerminal
import org.example.project.testutils.seed.invoicing.invoicingTestApp
import org.example.project.testutils.seed.platform.statisticsRepository
import org.example.project.testutils.seed.sales.receivablePaymentType
import org.example.project.utils.formatter.currentTimeStamp
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import java.math.BigDecimal
import kotlin.test.assertEquals
import kotlin.test.assertNotNull

/**
 * A sale "auf Rechnung" whose outgoing invoice is later collected at the till by a receivable-clearing
 * bill. Turnover arose once — when the invoice was issued — so the Z-Bon's Umsatz leaves the clearing
 * out (DSFinV-K exports it as a Forderungsauflösung), and every other revenue figure must agree:
 * the sales overview, the per-employee Z-Bon rows, the browse groups and the financial overview.
 * The clearing's payment is real money, so the payment breakdowns keep it — and say how much of them
 * is Forderungsausgleich.
 *
 * | Bill    | Employee | billAmount | tip         | tender         |
 * |---------|----------|------------|-------------|----------------|
 * | sale    | admin    | 100.00     | 5.00 OWNER  | Bar 105.00     |
 * | account | waiter   | 50.00      | –           | Rechnung 50.00 |
 * | clear   | waiter   | 50.00      | –           | Karte 50.00    |
 *
 * Umsatz = 100 + 50 + 5 (owner tip) = 155.00; Zahlungsarten = 205.00; Forderungsausgleich = 50.00.
 * Before the fix the overview read 205.00 and the waiter's Z-Bon row 100.00.
 *
 * On TestDb since step 5 S4j: the day is seeded as rows (chosen bills, tenders and an ISSUED invoice no service
 * writes this way) on top of repository master data, the closing is read back with plain SQL (the twin of the Z-Bon
 * test entity and its summary relations), the statistics repository is built on the test's engine.
 */
@Tag("testdb")
@DisplayName("A receivable clearing is in the Zahlungsarten but in no Umsatz figure")
class StatisticsReceivableClearingReconciliationTest {
    private val today = currentTimeStamp().date
    private val rangeStart = today.minus(1, DateTimeUnit.DAY).atTime(0, 0, 0)
    private val rangeEnd = today.plus(1, DateTimeUnit.DAY).atTime(23, 59, 59)

    private val waiterNumber = "WAI-RC1"

    @Test
    fun `overview, Z-Bon rows and financial overview all reconcile with the Z-Bon Umsatz`() =
        invoicingTestApp(setupData = { it.seedDay() }) { client, db ->
            val token = TestAuthHelper.loginAsAdmin(client)
            val response = client.post("/api/z-bon") { bearerAuth(token) }
            assertEquals(HttpStatusCode.Created, response.status, "body: ${response.bodyAsText()}")

            run {
                val repo = db.statisticsRepository()
                val report = assertNotNull(db.latestZBon(), "a Z-Bon was created")
                val umsatz = report.totalPosRevenue
                // The fiscal figures this fix must NOT move.
                assertMoney("155.00", umsatz, "Z-Bon Umsatz: the sales and the owner tip, not the clearing")
                assertMoney("50.00", report.totalReceivableCleared, "Z-Bon Forderungsausgleich")
                assertMoney("205.00", report.paymentSummaryTotal, "Z-Bon Zahlungsarten keep the clearing")

                // Per-employee Umsatz rows + the owner-tip row add up to the Umsatz.
                val rows = report.employeeRows
                assertMoney("50.00", rows.getValue(waiterNumber).totalRevenue, "the collected receivable is not the waiter's turnover")
                assertMoney(umsatz.toPlainString(), rows.values.sumOf { it.totalRevenue } + report.adminTip, "Σ rows + owner tip")
                // …while the waiter's payment breakdown still shows the card money they took.
                assertMoney(
                    "100.00",
                    rows.getValue(waiterNumber).paymentBreakdownTotal,
                    "the waiter's payments: Rechnung 50 + Karte 50",
                )

                val overview = db.seed.read { repo.getSalesOverviewSummary(rangeStart, rangeEnd, "EUR", null, false) }
                assertMoney(umsatz.toPlainString(), BigDecimal(overview.totalRevenue), "overview Umsatz == Z-Bon Umsatz")
                assertMoney("150.00", BigDecimal(overview.billedRevenue), "billed revenue: the two sales")
                assertEquals(2, overview.totalBillCount, "a clearing is not a sale")
                assertMoney("50.00", BigDecimal(overview.receivableCleared), "overview Forderungsausgleich")
                val paymentTotal = overview.revenueByPaymentMethod.sumOf { BigDecimal(it.amount) }
                assertMoney("205.00", paymentTotal, "overview Zahlungsarten keep the clearing payment")
                assertMoney(
                    "50.00",
                    BigDecimal(overview.revenueByPaymentMethod.single { it.paymentTypeDE == "Karte" }.amount),
                    "the card clearing is in the payment breakdown",
                )
                // The difference is explained, not silent.
                assertMoney(
                    paymentTotal.toPlainString(),
                    BigDecimal(overview.totalRevenue) + BigDecimal(overview.receivableCleared),
                    "Zahlungsarten = Umsatz + Forderungsausgleich",
                )

                val groups =
                    db.seed
                        .read { repo.getPaginatedEmployeeGroups(rangeStart, rangeEnd) }
                        .employeeGroups
                        .associateBy { it.employeeNumber }
                assertMoney("50.00", BigDecimal(groups.getValue(waiterNumber).totalRevenue), "browse group: waiter Umsatz")
                assertEquals(1, groups.getValue(waiterNumber).billCount, "browse group: one sale")
                assertMoney(
                    umsatz.toPlainString(),
                    groups.values.sumOf { BigDecimal(it.totalRevenue) },
                    "browse groups add up to the Umsatz",
                )

                val financial = db.seed.read { repo.getFinancialOverview(rangeStart, rangeEnd, "EUR", null, false) }
                assertMoney(umsatz.toPlainString(), BigDecimal(financial.grossRevenue), "Monatsabschluss Bruttoumsatz == Z-Bon Umsatz")
                assertMoney("50.00", BigDecimal(financial.receivableCleared), "financial Forderungsausgleich")
                assertMoney(
                    "205.00",
                    financial.paymentMethodBreakdown.values.sumOf { BigDecimal(it.totalAmount) },
                    "financial payment breakdown keeps the clearing",
                )
                assertMoney(
                    financial.grossRevenue,
                    financial.dailyFinancialSummary.values.sumOf { BigDecimal(it.grossRevenue) },
                    "the daily series sums to the headline",
                )
            }
        }

    private fun assertMoney(
        expected: String,
        actual: BigDecimal,
        message: String,
    ) = assertEquals(0, BigDecimal(expected).compareTo(actual), "$message: expected $expected, was ${actual.toPlainString()}")

    /** One employee's Z-Bon row: its Umsatz and the sum of its payment breakdown. */
    private data class EmployeeRow(
        val totalRevenue: BigDecimal,
        val paymentBreakdownTotal: BigDecimal,
    )

    /** What the assertions read of a closing: the twin of the Z-Bon test entity and its summary relations. */
    private data class ClosingRead(
        val totalPosRevenue: BigDecimal,
        val totalReceivableCleared: BigDecimal,
        val adminTip: BigDecimal,
        val paymentSummaryTotal: BigDecimal,
        val employeeRows: Map<String?, EmployeeRow>,
    )

    /** The newest Z-Bon (highest `zbon_id`), or null, read with plain SQL. */
    private fun TestDbScope.latestZBon(): ClosingRead? {
        val z =
            sql
                .rows("SELECT zbon_id, total_pos_revenue, total_receivable_cleared, admin_tip_revenue FROM zbon ORDER BY zbon_id DESC LIMIT 1")
                .firstOrNull() ?: return null
        val id = (z["zbon_id"] as Number).toLong()
        val payments = sql.rows("SELECT amount FROM zbon_payment_summary WHERE zbon_id = ?", id).sumOf { it["amount"] as BigDecimal }
        val employees =
            sql
                .rows(
                    "SELECT s.id, e.employee_number, s.total_revenue FROM employee_zbon_summary s JOIN employees e ON e.employee_id = s.employee_id " +
                        "WHERE s.z_bon_id = ? ORDER BY s.id",
                    id,
                ).associate { row ->
                    val breakdown =
                        sql
                            .rows("SELECT amount FROM employee_zbon_payment_breakdown WHERE employee_zbon_summary_id = ?", row["id"])
                            .sumOf { it["amount"] as BigDecimal }
                    row["employee_number"] as String? to EmployeeRow(row["total_revenue"] as BigDecimal, breakdown)
                }
        return ClosingRead(
            totalPosRevenue = z["total_pos_revenue"] as BigDecimal,
            totalReceivableCleared = z["total_receivable_cleared"] as BigDecimal,
            adminTip = z["admin_tip_revenue"] as BigDecimal,
            paymentSummaryTotal = payments,
            employeeRows = employees,
        )
    }

    private fun TestDbScope.seedDay() {
        val admin = seed.admin()
        val waiter = seed.cashier(employeeNumber = waiterNumber, username = "waiter-rc1")
        val shop = seed.shop()
        val vat19 = seed.defaultVatRates()[0]
        val cash = seed.paymentType("Bar", isCash = true)
        val receivableTender = seed.receivablePaymentType("Rechnung")
        val card = seed.paymentType("Karte", isCash = false)
        val tws = seed.tableWithSession("RCR1")
        val now = currentTimeStamp()
        seed.deviceTerminal("unknown", "TERM-TEST")
        seed.completeAndFree(tws)

        fun sale(
            employeeId: java.util.UUID,
            number: String,
            amount: String,
            tip: String,
            tenderId: Long,
            createsReceivable: Boolean,
            net: String,
            vatAmount: String,
        ): Long {
            val paid = BigDecimal(amount) + BigDecimal(tip)
            val bill =
                seed.billRow(
                    employeeId = employeeId,
                    sessionId = tws.sessionId,
                    billNumber = number,
                    billAmount = amount,
                    paidAmount = paid.toPlainString(),
                    tips = tip,
                    startTime = now,
                    extra = listOf("tip_recipient" to TipRecipient.OWNER),
                )
            seed.rows.insert(
                "bill_vat_detail",
                "bill_id" to bill,
                "vat_id" to vat19,
                "net_amount" to BigDecimal(net),
                "vat_amount" to BigDecimal(vatAmount),
                "total_amount" to paid,
            )
            seed.paymentRow(bill, tenderId, paid.toPlainString(), now, extra = listOf("creates_receivable" to createsReceivable))
            return bill
        }

        // The admin's cash sale with a taxable owner tip (TrinkgeldAG, folded into the 19 % row).
        sale(admin.id, "RCR-SALE", "100.00", "5.00", cash.id, false, "88.24", "16.76")
        // The waiter's sale "auf Rechnung": the turnover of the invoice below.
        val accountBill = sale(waiter.id, "RCR-ACC", "50.00", "0.00", receivableTender, true, "42.02", "7.98")

        val invoice =
            seed.rows.insert(
                "sales_invoice",
                "shop_id" to shop.shopId,
                "revenue_origin" to RevenueOrigin.POS_RECEIVABLE,
                "status" to SalesInvoiceStatus.ISSUED,
                "buyer_name" to "Catering Nord GmbH",
                "issue_date" to now,
                "service_date" to now,
                "bill_id" to accountBill,
                "created_at" to now,
            )

        // The waiter collects the invoice by card — shaped as SalesInvoiceServiceImpl.settleAtTill
        // writes it: no items, no VAT rows, no tip.
        val clearingBill =
            seed.billRow(
                employeeId = waiter.id,
                sessionId = tws.sessionId,
                billNumber = "RCR-CLR",
                billAmount = "50.00",
                startTime = now,
                extra = listOf("clears_sales_invoice_id" to invoice),
            )
        seed.paymentRow(clearingBill, card.id, "50.00", now, extra = listOf("creates_receivable" to false))
    }
}
