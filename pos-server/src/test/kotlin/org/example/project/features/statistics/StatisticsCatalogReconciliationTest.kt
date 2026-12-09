package org.example.project.features.statistics

import kotlinx.datetime.DateTimeUnit
import kotlinx.datetime.atTime
import kotlinx.datetime.minus
import kotlinx.datetime.plus
import org.example.project.core.domain.enums.bill.PaymentStatus
import org.example.project.core.domain.enums.bill.TipRecipient
import org.example.project.core.domain.enums.order.ItemStatus
import org.example.project.core.domain.enums.promotion.DiscountType
import org.example.project.core.domain.enums.promotion.PromotionScope
import org.example.project.features.product.domain.models.ProductRecord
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
 * admin17 NOTE-11: the Katalog's category "Umsatz" summed to the list prices (279,90 € + extras
 * 4,00 €) under an Umsatz tile of 258,52 € — after 29,38 € of Rabatte and including a 4,00 € owner tip.
 *
 * A category is now what its lines were charged (finalPrice: extras in, manual line discount out)
 * less the item promotions granted on them. The bill-wide promotions and the owner tips, which belong
 * to no line, come back once as reconciliation figures, and the three add up to the overview's Umsatz.
 */
@Tag("testdb")
@DisplayName("Katalog categories reconcile with the Umsatz tile")
class StatisticsCatalogReconciliationTest {
    private lateinit var db: TestDbScope

    private val repo by lazy { db.statisticsRepository() }

    private val today = currentTimeStamp().date
    private val rangeStart = today.minus(1, DateTimeUnit.DAY).atTime(0, 0, 0)
    private val rangeEnd = today.plus(1, DateTimeUnit.DAY).atTime(23, 59, 59)

    private class Sale(
        val gross: String,
        val promotion: String = "0",
        val discount: String = "0",
        val tips: String = "0",
        val recipient: TipRecipient = TipRecipient.EMPLOYEE,
    )

    private fun seed() {
        val admin = db.seed.admin()
        val drinks = db.seed.category(name = "Drinks")
        val food = db.seed.category(name = "Food")
        val cola = db.seed.product(categoryId = drinks.id, name = "Cola", productNumber = "REC-COLA", price = "4.5000")
        val pasta = db.seed.product(categoryId = food.id, name = "Nudeln", productNumber = "REC-PASTA", price = "12.0000")
        val vat = db.seed.defaultVatRates()[0]
        val cash = db.seed.paymentType(name = "Cash")
        val tws = db.seed.tableWithSessionRef("RECON")
        val billTime = today.atTime(12, 0, 0)

        run {
            val session = tws.session

            fun promotion(
                name: String,
                scope: PromotionScope,
            ) = db.seed
                .row(
                    "promotion",
                    "name" to name,
                    "discount_type" to DiscountType.FIXED_AMOUNT,
                    "discount_value" to BigDecimal("1.0000"),
                    "scope" to scope,
                    "valid_from" to billTime,
                    "created_by" to admin.id,
                    "created_at" to billTime,
                ).id
            val itemPromo = promotion("Nudel-Aktion", PromotionScope.ITEM_SPECIFIC)
            val billPromo = promotion("Abendrabatt", PromotionScope.BILL_WIDE)

            fun bill(
                number: String,
                sale: Sale,
            ): BillRef {
                val paid = BigDecimal(sale.gross) - BigDecimal(sale.promotion) + BigDecimal(sale.tips)
                val bill =
                    db.seed.billRow(
                        "employee_id" to session.employeeId,
                        "table_session" to session.id,
                        "bill_number" to number,
                        "bill_amount" to BigDecimal(sale.gross),
                        "promotion_amount" to BigDecimal(sale.promotion),
                        "discount_amount" to BigDecimal(sale.discount),
                        "tips" to BigDecimal(sale.tips),
                        "tip_recipient" to sale.recipient,
                        "paid_amount" to paid,
                        "start_time" to billTime,
                        "end_time" to billTime,
                        "is_training" to false,
                    )
                db.seed.row(
                    "payment",
                    "bill_id" to bill.id,
                    "payment_type_id" to cash.id,
                    "amount" to paid,
                    "payment_status" to PaymentStatus.COMPLETED,
                    "payment_time" to billTime,
                    "currency" to "EUR",
                )
                return bill
            }

            fun line(
                bill: BillRef,
                product: ProductRecord,
                unit: String,
                charged: String,
            ) = db.seed.row(
                "t_order_item",
                "table_session_id" to session.id,
                "bill_id" to bill.id,
                "product_id" to product.id,
                "unit_price" to BigDecimal(unit),
                "final_price" to BigDecimal(charged),
                "item_status" to ItemStatus.PAID,
                "vat_id" to vat,
                "take_away" to false,
            )

            // Bill A: Cola 4,50 + 0,50 extra = 5,00; Nudeln 12,00 with a 2,00 item promotion; a
            // 1,00 bill-wide promotion; a 4,00 OWNER tip. billAmount 17,00, promotions 3,00.
            val a = bill("REC-A", Sale(gross = "17.0000", promotion = "3.0000", tips = "4.0000", recipient = TipRecipient.OWNER))
            line(a, cola, unit = "4.5000", charged = "5.0000")
            val pastaLine = line(a, pasta, unit = "12.0000", charged = "12.0000")
            db.seed.row(
                "bill_promotion",
                "bill_id" to a.id,
                "promotion_id" to itemPromo,
                "order_item_id" to pastaLine.id,
                "deducted_amount" to BigDecimal("2.0000"),
                "applied_by" to admin.id,
                "applied_at" to billTime,
            )
            db.seed.row(
                "bill_promotion",
                "bill_id" to a.id,
                "promotion_id" to billPromo,
                "deducted_amount" to BigDecimal("1.0000"),
                "applied_by" to admin.id,
                "applied_at" to billTime,
            )

            // Bill B: Cola at a 50 % manual line discount (2,25 charged) and a 2,00 EMPLOYEE tip,
            // which is not turnover.
            val b = bill("REC-B", Sale(gross = "2.2500", discount = "2.2500", tips = "2.0000"))
            line(b, cola, unit = "4.5000", charged = "2.2500")
        }
    }

    private fun assertMoney(
        expected: String,
        actual: String,
        message: String,
    ) = assertEquals(0, BigDecimal(expected).compareTo(BigDecimal(actual)), "$message (expected $expected, got $actual)")

    @Test
    fun `categories are charged revenue net of item promotions and reconcile with the Umsatz tile`() =
        testDbApp(setupData = { scope ->
            db = scope
            seed()
        }) { _, _ ->
            db.seed.read {
                val categories = repo.getCategoryPerformance(rangeStart, rangeEnd, "EUR", trainingOnly = false)
                val byName = categories.categoryMetrics.associateBy { it.categoryName }
                assertMoney("7.25", byName.getValue("Drinks").totalRevenue, "5,00 incl. extra + 2,25 after the line discount")
                assertMoney("10.00", byName.getValue("Food").totalRevenue, "12,00 less its 2,00 item promotion")
                assertMoney("1.00", categories.billWidePromotions, "only the promotion that sits on no line")
                assertMoney("4.00", categories.ownerTips, "the owner tip; the employee tip is not turnover")
                assertMoney("20.25", categories.reconciledRevenue, "17,25 − 1,00 + 4,00")

                val overview = repo.getSalesOverviewSummary(rangeStart, rangeEnd, "EUR", null, false)
                assertMoney(overview.totalRevenue, categories.reconciledRevenue, "the column adds up to the Umsatz tile")
            }
        }

    @Test
    fun `product revenue is the same net figure the categories regroup`() =
        testDbApp(setupData = { scope ->
            db = scope
            seed()
        }) { _, _ ->
            db.seed.read {
                val products = repo.getBestSellers(rangeStart, rangeEnd, "EUR", trainingOnly = false)
                assertEquals(listOf("Nudeln", "Cola"), products.topProductsByRevenue.map { it.productName }, "ranked by net revenue")
                assertMoney("10.00", products.topProductsByRevenue[0].revenue, "Nudeln")
                assertMoney("7.25", products.topProductsByRevenue[1].revenue, "Cola")
                assertEquals(listOf("Cola", "Nudeln"), products.topProductsByQuantity.map { it.productName }, "2 Cola before 1 Nudeln")
                assertEquals(2, products.uniqueProductsSold)
            }
        }
}
