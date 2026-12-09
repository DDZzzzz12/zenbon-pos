package org.example.project.features.statistics

import kotlinx.datetime.LocalDate
import kotlinx.datetime.atTime
import org.example.project.core.domain.enums.bill.PaymentStatus
import org.example.project.testutils.seed.TestDbScope
import org.example.project.testutils.seed.platform.billRow
import org.example.project.testutils.seed.platform.row
import org.example.project.testutils.seed.platform.statisticsRepository
import org.example.project.testutils.seed.platform.tableWithSessionRef
import org.example.project.testutils.seed.platform.zBonRef
import org.example.project.testutils.seed.testDbApp
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import java.math.BigDecimal
import kotlin.test.assertEquals

@Tag("testdb")
@DisplayName("Financial overview Z-Bon attribution")
class StatisticsFinancialAttributionTest {
    private lateinit var db: TestDbScope

    private val repo by lazy { db.statisticsRepository() }

    private val zbonStart = LocalDate(2026, 5, 31).atTime(23, 0, 0)
    private val zbonEnd = LocalDate(2026, 6, 1).atTime(22, 0, 0)
    private val mayStart = LocalDate(2026, 5, 1).atTime(0, 0, 0)
    private val mayEnd = LocalDate(2026, 5, 31).atTime(23, 59, 59)
    private val juneStart = LocalDate(2026, 6, 1).atTime(0, 0, 0)
    private val juneEnd = LocalDate(2026, 6, 30).atTime(23, 59, 59)
    private val openBillTime = LocalDate(2026, 6, 15).atTime(12, 0, 0)
    private val openBillBefore = LocalDate(2026, 6, 15).atTime(11, 59, 59)

    @Test
    fun `a late bill's VAT and payment book to its Z-Bon's month, not its own`() =
        testDbApp(
            setupData = { scope ->
                db = scope

                val admin = db.seed.admin()
                val shop = db.seed.shop()
                val vat = db.seed.defaultVatRates()[0]
                val cash = db.seed.paymentType(name = "Cash")
                val tws = db.seed.tableWithSessionRef("FINATTR")
                val zbon =
                    db.seed.zBonRef(
                        shop = shop,
                        employee = admin,
                        start = zbonStart,
                        end = zbonEnd,
                        nummer = 1L,
                    )
                run {
                    val bill =
                        db.seed.billRow(
                            "employee_id" to tws.session.employeeId,
                            "table_session" to tws.session.id,
                            "bill_number" to "FIN-LATE",
                            "bill_amount" to BigDecimal("11.9000"),
                            "paid_amount" to BigDecimal("11.9000"),
                            "start_time" to LocalDate(2026, 5, 31).atTime(23, 30, 0),
                            "end_time" to LocalDate(2026, 5, 31).atTime(23, 30, 0),
                            "is_training" to false,
                            "zbon_id" to zbon.id,
                        )
                    db.seed.row(
                        "payment",
                        "bill_id" to bill.id,
                        "payment_type_id" to cash.id,
                        "amount" to BigDecimal("11.9000"),
                        "payment_status" to PaymentStatus.COMPLETED,
                        "payment_time" to LocalDate(2026, 5, 31).atTime(23, 30, 0),
                        "currency" to "EUR",
                    )
                    db.seed.row(
                        "bill_vat_detail",
                        "bill_id" to bill.id,
                        "vat_id" to vat,
                        "net_amount" to BigDecimal("10.0000"),
                        "vat_amount" to BigDecimal("1.9000"),
                        "total_amount" to BigDecimal("11.9000"),
                    )
                }
            },
        ) { _, _ ->
            db.seed.read {
                val may = repo.getFinancialOverview(mayStart, mayEnd, "EUR", null, false)
                assertEquals("0.00", may.grossRevenue, "May must not claim a bill whose Z-Bon closed in June")

                val june = repo.getFinancialOverview(juneStart, juneEnd, "EUR", null, false)
                assertEquals("11.90", june.grossRevenue, "June owns the whole Z-Bon's gross")
                assertEquals(
                    "1.90",
                    june.vatBreakdown.values
                        .single()
                        .vatAmount,
                    "and its VAT",
                )
                assertEquals("11.90", june.paymentMethodBreakdown.getValue("Cash").totalAmount, "and its cash payment")
            }
        }

    /**
     * A bill that has not yet been closed into a Z-Bon must be attributed to when it was settled,
     * not to "now".
     *
     * The fallback used to be `dateTimeLiteral(currentTimeStamp())`, rendered when the query was
     * BUILT. An un-booked bill therefore carried an attributed time of the moment the report ran, so
     * any window ending even fractionally earlier excluded it — a flaky, data-dependent under-count
     * that got worse the longer a shift stayed open. This pins the boundary case: the window ends at
     * exactly the bill's endTime, which `lessEq` must include.
     */
    @Test
    fun `an un-booked bill is attributed to its own endTime, not to now`() =
        testDbApp(
            setupData = { scope ->
                db = scope

                val admin = db.seed.admin()
                db.seed.shop()
                val vat = db.seed.defaultVatRates()[0]
                val cash = db.seed.paymentType(name = "Cash")
                val tws = db.seed.tableWithSessionRef("FINOPEN")
                run {
                    val bill =
                        // Deliberately no Z-Bon: this is the fallback leg.
                        db.seed.billRow(
                            "employee_id" to tws.session.employeeId,
                            "table_session" to tws.session.id,
                            "bill_number" to "FIN-OPEN",
                            "bill_amount" to BigDecimal("11.9000"),
                            "paid_amount" to BigDecimal("11.9000"),
                            "start_time" to openBillTime,
                            "end_time" to openBillTime,
                            "is_training" to false,
                        )
                    db.seed.row(
                        "payment",
                        "bill_id" to bill.id,
                        "payment_type_id" to cash.id,
                        "amount" to BigDecimal("11.9000"),
                        "payment_status" to PaymentStatus.COMPLETED,
                        "payment_time" to openBillTime,
                        "currency" to "EUR",
                    )
                    db.seed.row(
                        "bill_vat_detail",
                        "bill_id" to bill.id,
                        "vat_id" to vat,
                        "net_amount" to BigDecimal("10.0000"),
                        "vat_amount" to BigDecimal("1.9000"),
                        "total_amount" to BigDecimal("11.9000"),
                    )
                }
                admin
            },
        ) { _, _ ->
            db.seed.read {
                val exact = repo.getFinancialOverview(juneStart, openBillTime, "EUR", null, false)
                assertEquals(
                    "11.90",
                    exact.grossRevenue,
                    "a window ending exactly at the bill's endTime must include it; " +
                        "the old now() fallback attributed it to report time and dropped it",
                )

                val before = repo.getFinancialOverview(juneStart, openBillBefore, "EUR", null, false)
                assertEquals(
                    "0.00",
                    before.grossRevenue,
                    "and a window ending one second earlier must still exclude it",
                )
            }
        }
}
