package org.example.project.features.statistics

import kotlinx.datetime.DateTimeUnit
import kotlinx.datetime.atTime
import kotlinx.datetime.minus
import kotlinx.datetime.plus
import org.example.project.core.domain.enums.bill.PaymentStatus
import org.example.project.core.domain.enums.bill.StornoReason
import org.example.project.core.domain.enums.order.ItemStatus
import org.example.project.core.domain.enums.promotion.DiscountType
import org.example.project.core.domain.enums.promotion.PromotionScope
import org.example.project.testutils.seed.TestDbScope
import org.example.project.testutils.seed.platform.BillRef
import org.example.project.testutils.seed.platform.billRow
import org.example.project.testutils.seed.platform.row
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
 * admin16 FAIL-3 / FAIL-4: the Berichte "Aktionen" and "Katalog" sections counted the promotions and
 * the product lines of every bill in the window — a cancelled original included. A Zahlartwechsel
 * therefore counted its items twice (original + Neubuchung) and an ordinary Storno's items once
 * although the sale no longer stands; the live day showed 28 Cola for 15 on standing receipts and
 * categories summing to 430,30 € on a 258,52 € day.
 *
 * Both now count ACTIVE bills only (`activeBillOp`, the SQL twin of the Z-Bon's
 * `DrawerCashDerivation.activeBills`): neither a Storno nor a cancelled original. The Neubuchung
 * counts, so a Zahlartwechsel's items and promotions count exactly once.
 *
 * Seeded as BillServiceImpl writes them: a Storno carries no order items (they are duplicated onto
 * the Neubuchung), points `deletedBill` at the original, and the original gets `deletingReason`.
 */
@Tag("testdb")
@DisplayName("Katalog + Aktionen count active bills only")
class StatisticsCatalogActiveBillsTest {
    private lateinit var db: TestDbScope

    private val repo by lazy { db.statisticsRepository() }

    private val today = currentTimeStamp().date
    private val rangeStart = today.minus(1, DateTimeUnit.DAY).atTime(0, 0, 0)
    private val rangeEnd = today.plus(1, DateTimeUnit.DAY).atTime(23, 59, 59)

    private fun seed() {
        val admin = db.seed.admin()
        val category = db.seed.category(name = "Drinks")
        val cola =
            db.seed.product(
                categoryId = category.id,
                name = "Cola",
                productNumber = "ACT-COLA",
                price = "4.5000",
            )
        val vat = db.seed.defaultVatRates()[0]
        val cash = db.seed.paymentType(name = "Cash")
        val tws = db.seed.tableWithSessionRef("ACTIVE")
        val billTime = today.atTime(12, 0, 0)

        run {
            val session = tws.session
            val promoId =
                db.seed
                    .row(
                        "promotion",
                        "name" to "Abendrabatt",
                        "discount_type" to DiscountType.FIXED_AMOUNT,
                        "discount_value" to BigDecimal("1.0000"),
                        "scope" to PromotionScope.BILL_WIDE,
                        "valid_from" to billTime,
                        "created_by" to admin.id,
                        "created_at" to billTime,
                    ).id

            fun bill(
                number: String,
                gross: String,
                promotion: String = "0",
            ): BillRef {
                val bill =
                    db.seed.billRow(
                        "employee_id" to session.employeeId,
                        "table_session" to session.id,
                        "bill_number" to number,
                        "bill_amount" to BigDecimal(gross),
                        "promotion_amount" to BigDecimal(promotion),
                        "paid_amount" to BigDecimal(gross) - BigDecimal(promotion),
                        "start_time" to billTime,
                        "end_time" to billTime,
                        "is_training" to false,
                    )
                db.seed.row(
                    "payment",
                    "bill_id" to bill.id,
                    "payment_type_id" to cash.id,
                    "amount" to BigDecimal(gross) - BigDecimal(promotion),
                    "payment_status" to PaymentStatus.COMPLETED,
                    "payment_time" to billTime,
                    "currency" to "EUR",
                )
                return bill
            }

            fun colas(
                bill: BillRef,
                count: Int,
            ) = repeat(count) {
                val item =
                    db.seed.row(
                        "t_order_item",
                        "table_session_id" to session.id,
                        "bill_id" to bill.id,
                        "product_id" to cola.id,
                        "unit_price" to BigDecimal("4.5000"),
                        "final_price" to BigDecimal("4.5000"),
                        "item_status" to ItemStatus.PAID,
                        "vat_id" to vat,
                        "take_away" to false,
                    )
                db.seed.row(
                    "item_extras",
                    "order_item_id" to item.id,
                    "option_name_snapshot" to "Eis",
                    "group_name_snapshot" to "Extras",
                    "quantity" to 1,
                    "price_delta_snapshot" to BigDecimal("0.0000"),
                )
            }

            fun promotion(
                bill: BillRef,
                amount: String,
            ) = db.seed.row(
                "bill_promotion",
                "bill_id" to bill.id,
                "promotion_id" to promoId,
                "deducted_amount" to BigDecimal(amount),
                "applied_by" to admin.id,
                "applied_at" to billTime,
            )

            // Standing sale: 2 Cola, 1,00 € promotion — counts.
            val standing = bill("ACT-1", "9.0000", promotion = "1.0000")
            colas(standing, 2)
            promotion(standing, "1.0000")

            // Ordinary Storno: 3 Cola + 1,00 € promotion on a sale that no longer stands — nothing counts.
            val stornoed = bill("ACT-2", "13.5000", promotion = "1.0000")
            colas(stornoed, 3)
            promotion(stornoed, "1.0000")
            bill("ACT-2-ST", "-12.5000").apply { deletedBill = stornoed }
            stornoed.deletingReason = "ACT-2-ST : falsch gebucht"

            // Zahlartwechsel: original (cancelled) + Storno drop out, the Neubuchung counts once.
            val original = bill("ACT-3", "4.5000", promotion = "1.0000")
            colas(original, 1)
            promotion(original, "1.0000")
            bill("ACT-3-ST", "-3.5000").apply {
                deletedBill = original
                stornoReason = StornoReason.ZAHLARTWECHSEL
            }
            original.deletingReason = "ACT-3-ST : Zahlartwechsel"
            val rebooking = bill("ACT-3-NEU", "4.5000", promotion = "1.0000").apply { rebooksBill = original }
            colas(rebooking, 1)
            promotion(rebooking, "1.0000")
        }
    }

    private fun assertMoney(
        expected: String,
        actual: String,
        message: String,
    ) = assertEquals(0, BigDecimal(expected).compareTo(BigDecimal(actual)), "$message (expected $expected, got $actual)")

    @Test
    fun `Katalog counts the items of active bills only, a Zahlartwechsel once`() =
        testDbApp(setupData = { scope ->
            db = scope
            seed()
        }) { _, _ ->
            db.seed.read {
                val cola =
                    repo
                        .getBestSellers(rangeStart, rangeEnd, "EUR", trainingOnly = false)
                        .topProductsByQuantity
                        .single()
                assertEquals(3, cola.quantitySold, "2 standing + 1 Neubuchung; the cancelled originals' 4 do not count")
                assertMoney("13.50", cola.revenue, "3 × 4,50")

                val drinks =
                    repo
                        .getCategoryPerformance(rangeStart, rangeEnd, "EUR", trainingOnly = false)
                        .categoryMetrics
                        .single()
                assertEquals(3, drinks.totalQuantitySold)
                assertMoney("13.50", drinks.totalRevenue, "category = the same product lines regrouped")

                // The category is what its lines were charged; the promotions here are bill-wide, so
                // they sit on no line and come back once as the reconciliation figure, taking the
                // column to the overview's takings (13,50 − 2,00 = 11,50).
                val categories = repo.getCategoryPerformance(rangeStart, rangeEnd, "EUR", trainingOnly = false)
                assertMoney("2.00", categories.billWidePromotions, "the active bills' bill-wide promotions only")
                val overview = repo.getFinancialOverview(rangeStart, rangeEnd, "EUR", null, false)
                assertMoney("11.50", overview.grossRevenue, "overview gross: active bills' takings")
                assertMoney(overview.grossRevenue, categories.reconciledRevenue, "categories reconcile with the overview")

                val extras = repo.getExtrasBreakdown(rangeStart, rangeEnd, "EUR", trainingOnly = false).single()
                assertEquals(3L, extras.timesChosen, "extras ride on the same active item lines")
            }
        }

    @Test
    fun `Aktionen counts the promotions of active bills only and matches the overview discounts`() =
        testDbApp(setupData = { scope ->
            db = scope
            seed()
        }) { _, _ ->
            db.seed.read {
                val promotion = repo.getPromotionBreakdown(rangeStart, rangeEnd, "EUR", trainingOnly = false).single()
                assertEquals(2L, promotion.timesApplied, "standing sale + Neubuchung; neither cancelled original")
                assertMoney("2.00", promotion.totalDeducted, "1,00 + 1,00")

                val overview = repo.getSalesOverviewSummary(rangeStart, rangeEnd, "EUR", null, false)
                assertMoney(
                    overview.totalDiscounts,
                    promotion.totalDeducted,
                    "Aktionen and the overview's Rabatte (the Z-Bon rule) must agree when no line discount exists",
                )
            }
        }
}
