package org.example.project.features.statistics

import kotlinx.datetime.DateTimeUnit
import kotlinx.datetime.atTime
import kotlinx.datetime.minus
import kotlinx.datetime.plus
import org.example.project.core.domain.enums.bill.StornoReason
import org.example.project.testutils.seed.TestDbScope
import org.example.project.testutils.seed.platform.billRow
import org.example.project.testutils.seed.platform.statisticsRepository
import org.example.project.testutils.seed.platform.tableWithSessionRef
import org.example.project.testutils.seed.testDbApp
import org.example.project.utils.formatter.currentTimeStamp
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import java.math.BigDecimal
import kotlin.test.assertEquals

/**
 * QA emu14 NOTE-5: Statistik "Rabatte" showed 0.00 for a day whose Z-Bon reported Rabatte 25.00,
 * because `totalDiscounts` summed only `bill.discountAmount` (manual line discounts) and ignored
 * `bill.promotionAmount`, which carries every bill-wide and item promotion. The Z-Bon has always
 * summed both over its active bills; statistics now does the same.
 */
@Tag("testdb")
@DisplayName("Statistics — Rabatte include promotions, over active bills only")
class StatisticsDiscountsIncludePromotionsTest {
    private lateinit var db: TestDbScope

    private val repo by lazy { db.statisticsRepository() }

    private val today = currentTimeStamp().date
    private val rangeStart = today.minus(1, DateTimeUnit.DAY).atTime(0, 0, 0)
    private val rangeEnd = today.plus(1, DateTimeUnit.DAY).atTime(23, 59, 59)

    @Test
    fun `totalDiscounts sums line discounts and promotions of active bills, a Zahlartwechsel once`() {
        testDbApp(
            setupData = { scope ->
                db = scope

                db.seed.admin()
                val tws = db.seed.tableWithSessionRef("DISC1")
                val billTime = today.atTime(12, 0, 0)

                run {
                    val session = tws.session
                    val employee = session.employeeId

                    fun bill(
                        number: String,
                        amount: String,
                        discount: String = "0",
                        promotion: String = "0",
                    ) = db.seed.billRow(
                        "employee_id" to employee,
                        "table_session" to session.id,
                        "bill_number" to number,
                        "bill_amount" to BigDecimal(amount),
                        "paid_amount" to BigDecimal(amount) - BigDecimal(promotion),
                        "discount_amount" to BigDecimal(discount),
                        "promotion_amount" to BigDecimal(promotion),
                        "start_time" to billTime,
                        "end_time" to billTime,
                        "is_training" to false,
                    )

                    // A manual line discount (2.00) and a bill-wide % promotion (3.00) on one bill.
                    bill("DISC-A", "30.0000", discount = "2.0000", promotion = "3.0000")
                    // Stacked item promotions (8.00) on another.
                    bill("DISC-B", "40.0000", promotion = "8.0000")

                    // An ordinary Storno: neither the original's nor the Storno's promotion counts.
                    val reversed = bill("DISC-C", "20.0000", promotion = "4.0000")
                    bill("DISC-C-ST", "-20.0000", promotion = "-4.0000").apply { deletedBill = reversed }
                    reversed.deletingReason = "wrong order"

                    // A Zahlartwechsel: original + Storno excluded, the Neubuchung (5.00) counts once.
                    val rebooked = bill("DISC-D", "25.0000", promotion = "5.0000")
                    bill("DISC-D-ST", "-25.0000", promotion = "-5.0000").apply {
                        deletedBill = rebooked
                        stornoReason = StornoReason.ZAHLARTWECHSEL
                    }
                    rebooked.deletingReason = "Zahlartwechsel"
                    bill("DISC-D-NEU", "25.0000", promotion = "5.0000")
                }

                db.seed.read {
                    val overview = repo.getSalesOverviewSummary(rangeStart, rangeEnd, "EUR", null, false)

                    assertEquals(
                        "18.00",
                        overview.totalDiscounts,
                        "2.00 line discount + 3.00 bill-wide + 8.00 item promotions + 5.00 Neubuchung; " +
                            "the reversed sale and both Stornos must not count",
                    )
                    // Revenue is unchanged by the fix: Σ paidAmount of the three active bills.
                    assertEquals("79.00", overview.totalRevenue)
                }
            },
        ) { _, _ -> }
    }
}
