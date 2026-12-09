package org.example.project.features.promotion

import kotlinx.coroutines.runBlocking
import org.example.project.core.domain.dto.bill.BillDto
import org.example.project.core.domain.dto.payment.PaymentDto
import org.example.project.core.domain.dto.promotion.PromotionDto
import org.example.project.core.domain.enums.promotion.DiscountType
import org.example.project.core.domain.enums.promotion.PromotionScope
import org.example.project.features.bill.data.service.BillNumberTracker
import org.example.project.features.bill.domain.service.BillService
import org.example.project.testutils.seed.decimal
import org.example.project.testutils.seed.sales.orderLine
import org.example.project.testutils.seed.sales.promotion
import org.example.project.testutils.seed.sales.setProductPrice
import org.example.project.testutils.seed.terminal
import org.example.project.testutils.seed.testDbApp
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import org.koin.core.context.GlobalContext
import java.math.BigDecimal
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * Creation-time validation rejects a FIXED_AMOUNT discount above its target product's price, but it
 * cannot be the only guard: the catalog price may be lowered afterwards, and an `allowCustomPrice`
 * item can be sold below catalog anyway. The runtime clamp in `BillServiceImpl`
 * (`minOf(discountValue, targetItem.finalPrice)`) is what actually prevents a negative line item —
 * which would put a negative gross into a VAT bucket and from there into the Z-Bon and the
 * DSFinV-K export.
 *
 * This test lowers the price after the promotion is created, which is exactly the case the
 * creation-time check cannot see. On TestDb (step 5 S4e): seeded through the repositories, read with plain SQL.
 */
@Tag("testdb")
@DisplayName("Promotion deduction clamp survives a later price drop")
class PromotionClampRegressionTest {
    private val deviceId = "promo-clamp-device"

    @AfterEach
    fun resetBillNumberTracker() = BillNumberTracker.clearAll()

    @Test
    fun `a FIXED_AMOUNT promotion is clamped to the item price after the product price is lowered`() {
        var billId = 0L
        testDbApp(
            setupData = { db ->
                val seed = db.seed
                val admin = seed.admin(employeeNumber = "CLMP_ADM", username = "clmp_adm")
                val vat19 = seed.defaultVatRates().first()
                val cash = seed.paymentType("Cash_CLMP", isCash = true)
                val tws = seed.tableWithSession("CLMPTBL", owner = admin.id)
                val category = seed.category("Clamp Cat")
                val product = seed.product(category.id, "Clamp Prod", "CLMP_P1", "19.0000")
                seed.terminal(deviceId, "TERM-PROMO-CLAMP")

                // Valid at creation: 19.00 discount on a 19.00 product (the boundary case).
                val promoId =
                    seed.promotion(
                        name = "19 EUR auf Clamp Prod",
                        discountType = DiscountType.FIXED_AMOUNT,
                        discountValue = "19.00",
                        scope = PromotionScope.ITEM_SPECIFIC,
                        createdBy = admin.id,
                        targetProductId = product.id,
                    )
                // The manager later lowers the price — the creation-time check cannot see this.
                seed.setProductPrice(product.id, "10.0000")
                val itemId = seed.orderLine(tws.sessionId, product.id, vat19, "10.00")

                val billService = GlobalContext.get().get<BillService>()
                val response =
                    runBlocking {
                        billService.createBill(
                            employeeId = admin.id.toString(),
                            deviceId = deviceId,
                            request =
                                BillDto.CreateBillRequestDto(
                                    tableSessionId = tws.sessionId,
                                    orderItems = listOf(itemId),
                                    billAmount = "10.00",
                                    tips = "0.00",
                                    // The item is fully discounted, so nothing is tendered.
                                    payments = listOf(PaymentDto.PaymentRequest(amount = "0.00", paymentTypeId = cash.id)),
                                    promotions =
                                        listOf(
                                            PromotionDto.PromotionApplyRequestDto(promotionId = promoId, orderItemId = itemId),
                                        ),
                                ),
                        )
                    }
                billId = response.billId
            },
        ) { _, db ->
            val promotionAmount =
                db.sql
                    .rows("SELECT promotion_amount FROM bill WHERE id = ?", billId)
                    .single()
                    .decimal("promotion_amount")
            val vatTotals = db.sql.rows("SELECT total_amount FROM bill_vat_detail WHERE bill_id = ?", billId).map { it.decimal("total_amount") }

            // Clamped to the item's 10.00, NOT the promotion's 19.00.
            assertEquals(
                0,
                promotionAmount.compareTo(BigDecimal("10.00")),
                "deduction must clamp to the item price after the drop, was $promotionAmount",
            )

            // The whole point of the clamp: no negative gross reaches a VAT bucket.
            vatTotals.forEach { total ->
                assertTrue(total.signum() >= 0, "a clamped promotion must never drive a VAT bucket negative, was $total")
            }
            assertEquals(0, vatTotals.fold(BigDecimal.ZERO, BigDecimal::add).compareTo(BigDecimal.ZERO), "a fully discounted bill nets to zero")
        }
    }
}
