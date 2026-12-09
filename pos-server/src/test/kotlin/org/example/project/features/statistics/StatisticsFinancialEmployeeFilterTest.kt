package org.example.project.features.statistics

import kotlinx.datetime.LocalDate
import kotlinx.datetime.atTime
import org.example.project.core.domain.enums.bill.PaymentStatus
import org.example.project.features.employee.domain.models.EmployeeRecord
import org.example.project.testutils.seed.TestDbScope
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

@Tag("testdb")
@DisplayName("Financial overview — one employee filter for every figure (E2E-2026-09-18 #9)")
class StatisticsFinancialEmployeeFilterTest {
    private lateinit var db: TestDbScope

    private val repo by lazy { db.statisticsRepository() }
    private val start = LocalDate(2026, 9, 1).atTime(0, 0, 0)
    private val end = LocalDate(2026, 9, 30).atTime(23, 59, 59)
    private val at = LocalDate(2026, 9, 18).atTime(12, 0, 0)

    private lateinit var cashierA: EmployeeRecord

    /** Two cashiers, one paid bill each, the cash tender named BAR (cash by flag, not by name). */
    private fun seed() {
        db.seed.shop()
        val vat = db.seed.defaultVatRates()[0]
        val cash = db.seed.paymentType(name = "BAR", isCash = true)
        cashierA = db.seed.cashier(employeeNumber = "FEA", username = "fea")
        val cashierB = db.seed.cashier(employeeNumber = "FEB", username = "feb")
        val tws = db.seed.tableWithSessionRef("FEF")
        run {
            listOf(Triple(cashierA, "11.9000", "10.0000"), Triple(cashierB, "23.8000", "20.0000"))
                .forEachIndexed { i, (emp, gross, net) ->
                    val bill =
                        db.seed.billRow(
                            "employee_id" to emp.id,
                            "table_session" to tws.session.id,
                            "bill_number" to "FEF-$i",
                            "bill_amount" to BigDecimal(gross),
                            "paid_amount" to BigDecimal(gross),
                            "start_time" to at,
                            "end_time" to at,
                            "is_training" to false,
                        )
                    db.seed.row(
                        "payment",
                        "bill_id" to bill.id,
                        "payment_type_id" to cash.id,
                        "amount" to BigDecimal(gross),
                        "payment_status" to PaymentStatus.COMPLETED,
                        "payment_time" to at,
                        "currency" to "EUR",
                    )
                    db.seed.row(
                        "bill_vat_detail",
                        "bill_id" to bill.id,
                        "vat_id" to vat,
                        "net_amount" to BigDecimal(net),
                        "vat_amount" to BigDecimal(gross) - BigDecimal(net),
                        "total_amount" to BigDecimal(gross),
                    )
                }
        }
    }

    @Test
    fun `an employee-filtered overview reports that employee's VAT, not the shop's`() =
        testDbApp(setupData = { scope ->
            db = scope
            seed()
        }) { _, _ ->
            val dto = db.seed.read { repo.getFinancialOverview(start, end, "EUR", cashierA.id, false) }

            assertEquals("11.90", dto.grossRevenue)
            assertEquals("10.00", dto.netRevenue, "was 11.90 - (1.90 + 3.80) = 6.20 with the shop-wide VAT")
            assertEquals(
                "1.90",
                dto.vatBreakdown.values
                    .single()
                    .vatAmount,
            )
            assertEquals("11.90", dto.cashFlow.cashSales, "BAR is cash by its is_cash flag")
        }

    @Test
    fun `the unfiltered overview is shop-wide`() =
        testDbApp(setupData = { scope ->
            db = scope
            seed()
        }) { _, _ ->
            val dto = db.seed.read { repo.getFinancialOverview(start, end, "EUR", null, false) }

            assertEquals("35.70", dto.grossRevenue)
            assertEquals("30.00", dto.netRevenue)
            assertEquals("35.70", dto.cashFlow.cashSales)
        }
}
