package org.example.project.features.statistics

import kotlinx.datetime.LocalDate
import kotlinx.datetime.atTime
import org.example.project.core.domain.dto.payment.PaymentDto
import org.example.project.core.domain.dto.statistics.PaymentMethodSummaryDto
import org.example.project.core.domain.dto.statistics.StatisticsDto
import org.example.project.core.domain.enums.bill.PaymentStatus
import org.example.project.features.employee.domain.models.EmployeeRecord
import org.example.project.features.payment.domain.models.PaymentTypeRecord
import org.example.project.testutils.seed.TestDbScope
import org.example.project.testutils.seed.platform.BillRef
import org.example.project.testutils.seed.platform.SessionRef
import org.example.project.testutils.seed.platform.billRow
import org.example.project.testutils.seed.platform.row
import org.example.project.testutils.seed.platform.statisticsRepository
import org.example.project.testutils.seed.platform.tableWithSessionRef
import org.example.project.testutils.seed.testDbApp
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import java.math.BigDecimal
import kotlin.test.assertEquals

/**
 * The per-method figures and the Zahlungsart filter of the statistics, over ordinary bills: a split
 * payment counts one payment per method and is found by each of its methods, and a cancelled bill
 * stays next to its Storno under the tender that was refunded.
 *
 * Bills are seeded as BillServiceImpl writes them: a Storno points `deletedBill` at the original,
 * marks the original with `deletingReason`, and refunds the original's own payment rows
 * (REFUNDED, `refundedBillId` = the Storno).
 */
@Tag("testdb")
@DisplayName("Statistics — payment methods and the Zahlungsart filter")
class StatisticsPaymentMethodTest {
    private lateinit var db: TestDbScope

    private val repo by lazy { db.statisticsRepository() }
    private val start = LocalDate(2026, 9, 1).atTime(0, 0, 0)
    private val end = LocalDate(2026, 9, 30).atTime(23, 59, 59)
    private val at = LocalDate(2026, 9, 27).atTime(12, 0, 0)

    private lateinit var cashier: EmployeeRecord
    private lateinit var session: SessionRef
    private lateinit var bar: PaymentTypeRecord
    private lateinit var ec: PaymentTypeRecord
    private lateinit var kk: PaymentTypeRecord

    private fun seedBase() {
        db.seed.shop()
        bar = db.seed.paymentType(name = "BAR", isCash = true)
        ec = db.seed.paymentType(name = "EC-KARTE", isCash = false)
        kk = db.seed.paymentType(name = "KREDITKARTE", isCash = false)
        cashier = db.seed.cashier(employeeNumber = "PMA", username = "pma")
        session = db.seed.tableWithSessionRef("PMS").session
    }

    private fun bill(
        number: String,
        amount: String,
        configure: BillRef.() -> Unit = {},
    ) = db.seed
        .billRow(
            "employee_id" to cashier.id,
            "table_session" to session.id,
            "bill_number" to number,
            "bill_amount" to BigDecimal(amount),
            "paid_amount" to BigDecimal(amount),
            "start_time" to at,
            "end_time" to at,
            "is_training" to false,
        ).apply(configure)

    private fun pay(
        bill: BillRef,
        type: PaymentTypeRecord,
        amount: String,
        refundedBy: BillRef? = null,
    ) = db.seed.row(
        "payment",
        "bill_id" to bill.id,
        "payment_type_id" to type.id,
        "amount" to BigDecimal(amount),
        "payment_status" to if (refundedBy == null) PaymentStatus.COMPLETED else PaymentStatus.REFUNDED,
        "payment_time" to at,
        "currency" to "EUR",
        "refunded_bill_id" to refundedBy?.id,
    )

    /** One bill paid 10.00 BAR + 20.00 EC. */
    private fun seedSplit() {
        seedBase()
        run {
            val bill = bill("RE-1", "30.00")
            pay(bill, bar, "10.00")
            pay(bill, ec, "20.00")
        }
    }

    /** RE-0 paid 10.60 EC and stornoed by RE-S, plus an untouched cash sale RE-9. */
    private fun seedCancelled() {
        seedBase()
        run {
            pay(bill("RE-9", "26.60"), bar, "26.60")
            val original = bill("RE-0", "10.60")
            original.deletingReason = "RE-S : Falsch gebucht"
            val storno = bill("RE-S", "-10.60") { deletedBill = original }
            pay(original, ec, "10.60", refundedBy = storno)
        }
    }

    private fun List<PaymentDto.PaymentSummary>.countOf(type: String): Int = filter { it.paymentTypeDE == type }.sumOf { it.paymentCount }

    private fun Map<String, PaymentMethodSummaryDto>.countOf(type: String): Int = this[type]?.transactionCount ?: 0

    private fun assertMoney(
        expected: String,
        actual: BigDecimal,
        what: String,
    ) = assertEquals(0, BigDecimal(expected).compareTo(actual), "$what: expected $expected, was ${actual.toPlainString()}")

    private fun billNumbersPaidWith(vararg types: String): List<String> =
        db.seed.read {
            repo
                .getPaginatedBills(start, end, null, 0, 50, StatisticsDto.StatisticsSortOption.OLDEST, false, types.toList())
                .bills
                .map { it.billNumber }
                .sorted()
        }

    @Test
    fun `a split payment counts one payment per method`() =
        testDbApp(setupData = { scope ->
            db = scope
            seedSplit()
        }) { _, _ ->
            val overview = db.seed.read { repo.getSalesOverviewSummary(start, end, "EUR", null, false) }
            assertEquals(1, overview.revenueByPaymentMethod.countOf("BAR"), "overview BAR payments")
            assertEquals(1, overview.revenueByPaymentMethod.countOf("EC-KARTE"), "overview EC payments")
            assertEquals(1, overview.totalBillCount, "one Rechnung")

            val financial = db.seed.read { repo.getFinancialOverview(start, end, "EUR", null, false) }
            assertEquals(1, financial.paymentMethodBreakdown.countOf("BAR"), "financial BAR payments")
            assertEquals(1, financial.paymentMethodBreakdown.countOf("EC-KARTE"), "financial EC payments")
            assertMoney("10.00", BigDecimal(financial.paymentMethodBreakdown.getValue("BAR").averageTransactionValue), "Ø BAR")
            assertMoney("20.00", BigDecimal(financial.paymentMethodBreakdown.getValue("EC-KARTE").averageTransactionValue), "Ø EC")
        }

    /**
     * UI review follow-up 7: the Finanzübersicht names a tender in the UI language, so each row also
     * carries the type's English and Chinese names. Display only: the key, the grouping and every
     * figure stay per German master name, and a type without a translation sends null.
     */
    @Test
    fun `the financial payment breakdown carries the translated names without changing a figure`() =
        testDbApp(
            setupData = { scope ->
                db = scope

                seedSplit()
                db.seed.rows.update("payment_type", mapOf("en_name" to "CASH", "ch_name" to "现金"), mapOf("id" to bar.id))
            },
        ) { _, _ ->
            val financial = db.seed.read { repo.getFinancialOverview(start, end, "EUR", null, false) }
            assertEquals(setOf("BAR", "EC-KARTE"), financial.paymentMethodBreakdown.keys, "keys stay the German names")
            val barRow = financial.paymentMethodBreakdown.getValue("BAR")
            assertEquals("BAR", barRow.paymentMethod)
            assertEquals("CASH", barRow.paymentMethodEN)
            assertEquals("现金", barRow.paymentMethodCH)
            assertEquals(1, barRow.transactionCount)
            assertMoney("10.00", BigDecimal(barRow.totalAmount), "BAR total")
            val ecRow = financial.paymentMethodBreakdown.getValue("EC-KARTE")
            assertEquals(null, ecRow.paymentMethodEN, "no translation stored")
            assertEquals(null, ecRow.paymentMethodCH, "no translation stored")
            assertMoney("20.00", BigDecimal(ecRow.totalAmount), "EC total")
        }

    @Test
    fun `a cancelled bill and its storno stay together under the tender that was refunded`() =
        testDbApp(setupData = { scope ->
            db = scope
            seedCancelled()
        }) { _, _ ->
            assertEquals(listOf("RE-9"), billNumbersPaidWith("BAR"), "BAR filter")
            assertEquals(listOf("RE-0", "RE-S"), billNumbersPaidWith("EC-KARTE"), "EC filter")
        }

    @Test
    fun `a split bill is found by each of its methods`() =
        testDbApp(setupData = { scope ->
            db = scope
            seedSplit()
        }) { _, _ ->
            assertEquals(listOf("RE-1"), billNumbersPaidWith("BAR"), "BAR filter")
            assertEquals(listOf("RE-1"), billNumbersPaidWith("EC-KARTE"), "EC filter")
            assertEquals(listOf("RE-1"), billNumbersPaidWith("BAR", "EC-KARTE"), "BAR or EC lists it once")
            assertEquals(emptyList(), billNumbersPaidWith("KREDITKARTE"), "KK filter")
        }
}
