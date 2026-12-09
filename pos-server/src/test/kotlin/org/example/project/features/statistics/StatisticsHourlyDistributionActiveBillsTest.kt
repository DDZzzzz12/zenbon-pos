package org.example.project.features.statistics

import kotlinx.datetime.LocalDate
import kotlinx.datetime.LocalDateTime
import kotlinx.datetime.atTime
import org.example.project.core.domain.enums.bill.PaymentStatus
import org.example.project.core.domain.enums.bill.StornoReason
import org.example.project.testutils.seed.TestDbScope
import org.example.project.testutils.seed.platform.BillRef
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
 * `getHourlySalesDistribution` summed the payments of every bill. A Zahlartwechsel across an hour
 * boundary — original at 10:55, Storno + Neubuchung at 11:05 — then showed the whole sale at 10
 * o'clock and a net zero at 11. With the active-bill rule only the Neubuchung counts, at 11.
 */
@Tag("testdb")
@DisplayName("Hourly distribution counts active bills only")
class StatisticsHourlyDistributionActiveBillsTest {
    private lateinit var db: TestDbScope

    private val repo by lazy { db.statisticsRepository() }
    private val day = LocalDate(2026, 10, 1)

    @Test
    fun `a Zahlartwechsel across an hour boundary counts once, in the Neubuchung's hour`() =
        testDbApp(
            setupData = { scope ->
                db = scope

                db.seed.admin()
                val cash = db.seed.paymentType(name = "Cash")
                val card = db.seed.paymentType(name = "Card")
                val tws = db.seed.tableWithSessionRef("HOUR")
                run {
                    val session = tws.session

                    fun bill(
                        number: String,
                        amount: String,
                        at: LocalDateTime,
                        paidWith: org.example.project.features.payment.domain.models.PaymentTypeRecord,
                    ): BillRef {
                        val bill =
                            db.seed.billRow(
                                "employee_id" to session.employeeId,
                                "table_session" to session.id,
                                "bill_number" to number,
                                "bill_amount" to BigDecimal(amount),
                                "paid_amount" to BigDecimal(amount),
                                "start_time" to at,
                                "end_time" to at,
                                "is_training" to false,
                            )
                        db.seed.row(
                            "payment",
                            "bill_id" to bill.id,
                            "payment_type_id" to paidWith.id,
                            "amount" to BigDecimal(amount),
                            "payment_status" to PaymentStatus.COMPLETED,
                            "payment_time" to at,
                            "currency" to "EUR",
                        )
                        return bill
                    }

                    val original = bill("HOUR-1", "17.90", day.atTime(10, 55), cash)
                    bill("HOUR-1-ST", "-17.90", day.atTime(11, 5), cash).apply {
                        deletedBill = original
                        stornoReason = StornoReason.ZAHLARTWECHSEL
                    }
                    original.deletingReason = "HOUR-1-ST : Zahlartwechsel"
                    bill("HOUR-1-NEU", "17.90", day.atTime(11, 5), card).apply { rebooksBill = original }
                }
            },
        ) { _, _ ->
            db.seed.read {
                val hourly = repo.getHourlySalesDistribution(day)
                assertEquals(setOf(11), hourly.keys, "the cancelled original's 10 o'clock bucket must not appear")
                assertEquals(0, BigDecimal("17.90").compareTo(BigDecimal(hourly.getValue(11))), "only the Neubuchung: ${hourly[11]}")
            }
        }
}
