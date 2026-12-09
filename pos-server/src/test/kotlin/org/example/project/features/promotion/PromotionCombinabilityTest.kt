package org.example.project.features.promotion

import io.ktor.http.HttpStatusCode
import kotlinx.coroutines.runBlocking
import org.example.project.core.domain.dto.bill.BillDto
import org.example.project.core.domain.dto.payment.PaymentDto
import org.example.project.core.domain.dto.promotion.PromotionDto
import org.example.project.core.domain.enums.promotion.DiscountType
import org.example.project.core.domain.enums.promotion.PromotionScope
import org.example.project.core.error.PosErrorCode
import org.example.project.features.bill.data.service.BillNumberTracker
import org.example.project.features.bill.domain.service.BillService
import org.example.project.infrastructure.errors.PosException
import org.example.project.testutils.seed.TestDbScope
import org.example.project.testutils.seed.TestSeed
import org.example.project.testutils.seed.decimal
import org.example.project.testutils.seed.long
import org.example.project.testutils.seed.sales.orderLine
import org.example.project.testutils.seed.sales.promotion
import org.example.project.testutils.seed.terminal
import org.example.project.testutils.seed.testDbApp
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import org.koin.core.context.GlobalContext
import java.math.BigDecimal
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * `Promotion.combinable` says whether a promotion may sit on a bill *alongside other promotions*
 * ("Nicht mit anderen Aktionen kombinierbar"). It is a different axis from `isMultiUse`, which says
 * whether the SAME promotion may be applied several times within one bill.
 *
 * Three cases are pinned here:
 *  1. the pre-existing stacking behaviour (ITEM_SPECIFIC first, BILL_WIDE on the remainder), which
 *     the new flag must not disturb for combinable promotions;
 *  2. a non-combinable promotion offered together with another one — rejected, and rejected before
 *     anything is written;
 *  3. the same non-combinable promotion on its own — applies normally.
 *
 * On TestDb (step 5 S4e): seeded through the repositories, read with plain SQL.
 */
@Tag("testdb")
@DisplayName("Promotion combinability guard")
class PromotionCombinabilityTest {
    private val deviceId = "promo-comb-device"

    @AfterEach
    fun resetBillNumberTracker() = BillNumberTracker.clearAll()

    /** Everything one of the three scenarios needs from the shared fixture. */
    private data class Fixture(
        val adminId: String,
        val sessionId: Long,
        val itemAId: Long,
        val itemBId: Long,
        val cashTypeId: Long,
        val itemPromotionId: Long,
        val billWidePromotionId: Long,
    )

    /**
     * A 23.50 bill at 19 %: a 19.00 item the ITEM_SPECIFIC promotion targets plus a 4.50 item it
     * does not. [nonCombinableItemPromotion] flips only the ITEM_SPECIFIC promotion's flag.
     */
    private fun TestSeed.buildFixture(
        prefix: String,
        nonCombinableItemPromotion: Boolean,
    ): Fixture {
        val admin = admin(employeeNumber = "${prefix}_ADM", username = "${prefix.lowercase()}_adm")
        val vat19 = defaultVatRates().first()
        val cash = paymentType("Cash_$prefix", isCash = true)
        val tws = tableWithSession("${prefix}TBL", owner = admin.id)
        val category = category("$prefix Cat")
        val productA = product(category.id, "$prefix Prod A", "${prefix}_P1", "19.0000")
        val productB = product(category.id, "$prefix Prod B", "${prefix}_P2", "4.5000")
        terminal("$deviceId-$prefix", "TERM-$prefix")
        val itemPromo =
            promotion(
                name = "5 EUR auf $prefix Prod A",
                discountType = DiscountType.FIXED_AMOUNT,
                discountValue = "5.00",
                scope = PromotionScope.ITEM_SPECIFIC,
                createdBy = admin.id,
                targetProductId = productA.id,
                combinable = !nonCombinableItemPromotion,
            )
        val billWidePromo =
            promotion(
                name = "10 % auf alles ($prefix)",
                discountType = DiscountType.PERCENTAGE,
                discountValue = "10.00",
                scope = PromotionScope.BILL_WIDE,
                createdBy = admin.id,
            )
        val itemA = orderLine(tws.sessionId, productA.id, vat19, "19.00")
        val itemB = orderLine(tws.sessionId, productB.id, vat19, "4.50")
        return Fixture(
            adminId = admin.id.toString(),
            sessionId = tws.sessionId,
            itemAId = itemA,
            itemBId = itemB,
            cashTypeId = cash.id,
            itemPromotionId = itemPromo,
            billWidePromotionId = billWidePromo,
        )
    }

    private fun TestDbScope.promotionAmountOf(billId: Long): BigDecimal =
        sql.rows("SELECT promotion_amount FROM bill WHERE id = ?", billId).single().decimal("promotion_amount")

    @Test
    @DisplayName("two combinable promotions still stack: ITEM_SPECIFIC first, BILL_WIDE on the remainder")
    fun combinablePromotionsStillStack() {
        var billId = 0L
        testDbApp(
            setupData = { db ->
                val f = db.seed.buildFixture("COMBOK", nonCombinableItemPromotion = false)
                val billService = GlobalContext.get().get<BillService>()
                val response =
                    runBlocking {
                        billService.createBill(
                            employeeId = f.adminId,
                            deviceId = "$deviceId-COMBOK",
                            request =
                                BillDto.CreateBillRequestDto(
                                    tableSessionId = f.sessionId,
                                    orderItems = listOf(f.itemAId, f.itemBId),
                                    billAmount = "23.50",
                                    tips = "0.00",
                                    // 23.50 - 5.00 - 1.85 = 16.65
                                    payments =
                                        listOf(
                                            PaymentDto.PaymentRequest(amount = "16.65", paymentTypeId = f.cashTypeId),
                                        ),
                                    promotions =
                                        listOf(
                                            PromotionDto.PromotionApplyRequestDto(
                                                promotionId = f.itemPromotionId,
                                                orderItemId = f.itemAId,
                                            ),
                                            PromotionDto.PromotionApplyRequestDto(
                                                promotionId = f.billWidePromotionId,
                                                orderItemId = null,
                                            ),
                                        ),
                                ),
                        )
                    }
                billId = response.billId
            },
        ) { _, db ->
            val promotionAmount = db.promotionAmountOf(billId)
            assertEquals(
                0,
                promotionAmount.compareTo(BigDecimal("6.85")),
                "5.00 first, then 10 % of the remaining 18.50 = 1.85; was $promotionAmount",
            )
            val details = db.sql.rows("SELECT total_amount, net_amount, vat_amount FROM bill_vat_detail WHERE bill_id = ?", billId)
            assertEquals(1, details.size, "one 19 % VAT group expected, was ${details.size}")
            val detail = details.single()
            val total = detail.decimal("total_amount")
            val net = detail.decimal("net_amount")
            val vat = detail.decimal("vat_amount")
            assertEquals(0, total.compareTo(BigDecimal("16.65")), "taxable base after both promotions, was $total")
            assertEquals(0, net.compareTo(BigDecimal("13.99")), "net was $net")
            assertEquals(0, vat.compareTo(BigDecimal("2.66")), "vat was $vat")
            assertEquals(2L, db.sql.long("SELECT count(*) FROM bill_promotion WHERE bill_id = ?", billId))
        }
    }

    @Test
    @DisplayName("a non-combinable promotion offered with another one is rejected and writes nothing")
    fun nonCombinablePromotionWithAnotherIsRejected() {
        var thrown: Throwable? = null
        var sessionId = 0L
        testDbApp(
            setupData = { db ->
                val f = db.seed.buildFixture("COMBNO", nonCombinableItemPromotion = true)
                sessionId = f.sessionId
                val billService = GlobalContext.get().get<BillService>()
                thrown =
                    runCatching {
                        runBlocking {
                            billService.createBill(
                                employeeId = f.adminId,
                                deviceId = "$deviceId-COMBNO",
                                request =
                                    BillDto.CreateBillRequestDto(
                                        tableSessionId = f.sessionId,
                                        orderItems = listOf(f.itemAId, f.itemBId),
                                        billAmount = "23.50",
                                        tips = "0.00",
                                        payments =
                                            listOf(
                                                PaymentDto.PaymentRequest(amount = "16.65", paymentTypeId = f.cashTypeId),
                                            ),
                                        promotions =
                                            listOf(
                                                PromotionDto.PromotionApplyRequestDto(
                                                    promotionId = f.itemPromotionId,
                                                    orderItemId = f.itemAId,
                                                ),
                                                PromotionDto.PromotionApplyRequestDto(
                                                    promotionId = f.billWidePromotionId,
                                                    orderItemId = null,
                                                ),
                                            ),
                                    ),
                            )
                        }
                    }.exceptionOrNull()
            },
        ) { _, db ->
            val error = assertNotNull(thrown, "createBill must reject a non-combinable promotion offered with another")
            val posException =
                generateSequence(error) { it.cause }
                    .filterIsInstance<PosException>()
                    .firstOrNull()
            assertNotNull(posException, "expected a PosException, got ${error::class.simpleName}: ${error.message}")
            assertEquals(PosErrorCode.PROMOTION_NOT_COMBINABLE, posException.code)
            assertEquals(HttpStatusCode.Conflict, posException.httpStatus)
            assertTrue(
                posException.message?.contains("5 EUR auf COMBNO Prod A") == true,
                "the message must name the offending promotion, was ${posException.message}",
            )

            assertEquals(0L, db.sql.long("SELECT count(*) FROM bill WHERE table_session = ?", sessionId), "a rejected bill must not be persisted")
            assertEquals(0L, db.sql.long("SELECT count(*) FROM bill_promotion"), "a rejected bill must write no BillPromotion rows")
        }
    }

    @Test
    @DisplayName("a non-combinable promotion applied alone still works")
    fun nonCombinablePromotionAloneApplies() {
        var billId = 0L
        testDbApp(
            setupData = { db ->
                val f = db.seed.buildFixture("CMBSOLO", nonCombinableItemPromotion = true)
                val billService = GlobalContext.get().get<BillService>()
                val response =
                    runBlocking {
                        billService.createBill(
                            employeeId = f.adminId,
                            deviceId = "$deviceId-CMBSOLO",
                            request =
                                BillDto.CreateBillRequestDto(
                                    tableSessionId = f.sessionId,
                                    orderItems = listOf(f.itemAId, f.itemBId),
                                    billAmount = "23.50",
                                    tips = "0.00",
                                    payments =
                                        listOf(
                                            PaymentDto.PaymentRequest(amount = "18.50", paymentTypeId = f.cashTypeId),
                                        ),
                                    promotions =
                                        listOf(
                                            PromotionDto.PromotionApplyRequestDto(
                                                promotionId = f.itemPromotionId,
                                                orderItemId = f.itemAId,
                                            ),
                                        ),
                                ),
                        )
                    }
                billId = response.billId
            },
        ) { _, db ->
            val promotionAmount = db.promotionAmountOf(billId)
            assertEquals(
                0,
                promotionAmount.compareTo(BigDecimal("5.00")),
                "a lone non-combinable promotion applies unchanged, was $promotionAmount",
            )
        }
    }
}
