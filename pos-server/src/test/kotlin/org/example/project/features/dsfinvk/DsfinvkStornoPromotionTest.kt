package org.example.project.features.dsfinvk

import org.example.project.core.domain.dto.dsfinvk.DsfinvkExportDto
import org.example.project.core.domain.enums.bill.PaymentStatus
import org.example.project.core.domain.enums.order.ItemStatus
import org.example.project.core.domain.enums.promotion.DiscountType
import org.example.project.core.domain.enums.promotion.PromotionScope
import org.example.project.testutils.seed.FiscalTestDb
import org.example.project.testutils.seed.createProduct
import org.example.project.testutils.seed.dsfinvkExportService
import org.example.project.testutils.seed.dsfinvkPeriodOf
import org.example.project.testutils.seed.tableSession
import org.example.project.testutils.seed.zBonRecord
import org.example.project.utils.formatter.currentTimeStamp
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import java.math.BigDecimal
import kotlin.test.assertEquals

/**
 * Pins the DSFinV-K promotion sign-flip fix for a bill storno (round-3 KABS-2).
 *
 * A sale with a BILL_WIDE promotion (100.00 item, −20.00 Rabatt, 80.00 cash) that is fully
 * storno'd must have its `businesscases.csv` Rabatt GV_TYP aggregate net to zero across the
 * original + reverse Belege of the closing. Reverse bills carry NO `BillPromotion` rows, so
 * the promotions query has to resolve them on the ORIGINAL bill (via `sourceBillId`, exactly
 * like the voucher-redemption block) and `promoSign` then negates the re-aggregation.
 * Previously the query used the reverse bill's OWN id, found nothing, and never reversed the
 * original's −20.00 Rabatt aggregate, leaving the Rabatt total at −20.00 after a full storno.
 */
@Tag("testdb")
@DisplayName("DSFinV-K promotion — storno nets the Rabatt aggregate (KABS-2)")
class DsfinvkStornoPromotionTest {
    private lateinit var db: FiscalTestDb

    private val service by lazy { db.seed.dsfinvkExportService() }

    @BeforeEach
    fun setup() {
        db = FiscalTestDb.open()
    }

    @AfterEach
    fun teardown() {
        db.close()
    }

    @Test
    fun `full storno of a promoted sale nets the Rabatt businesscases aggregate to zero`() =
        run {
            val admin = db.seed.admin()
            val shop = db.seed.shop()
            val vats = db.seed.defaultVatRates()
            val cash = db.seed.paymentType("Cash", isCash = true, isVoucher = false)
            val tws = db.seed.tableSession("SPR1")
            val category = db.seed.category("Storno Promo Cat")
            val product = db.seed.createProduct(category.id, "Storno Promo Product", "SPR001")
            val now = currentTimeStamp()

            db.fiscal.terminal(
                deviceId = "unknown",
                clientId = "TERM-SPR-TEST",
                registeredAt = now,
                lastSeenAt = now,
            )

            val zBon =
                db.fiscal.zBon(
                    shopId = shop.shopId,
                    employeeId = admin.id,
                    startTime = now,
                    endTime = now,
                    cancelledAmount = BigDecimal.ZERO,
                    totalDiscounts = BigDecimal.ZERO,
                    totalPosRevenue = BigDecimal.ZERO,
                    adminTip = BigDecimal.ZERO,
                    openingBalance = BigDecimal.ZERO,
                    expenses = BigDecimal.ZERO,
                    cashRevenue = BigDecimal.ZERO,
                    closingBalance = BigDecimal.ZERO,
                    createdAt = now,
                    trainingRevenue = BigDecimal.ZERO,
                    trainingBillCount = 0,
                    refundAmount = BigDecimal.ZERO,
                    stornoBillCount = 0,
                    zbonNummer = 1L,
                )

            val session = tws.sessionId
            val vat19 = vats[0]

            // Sale: 100.00 item, BILL_WIDE promotion deducting 20.00, 80.00 cash.
            val originalBill =
                db.fiscal.bill(
                    employeeId = admin.id,
                    tableSessionId = session,
                    billNumber = "SPR-1001",
                    billAmount = BigDecimal("100.00"),
                    promotionAmount = BigDecimal("20.00"),
                    paidAmount = BigDecimal("80.00"),
                    tips = BigDecimal.ZERO,
                    startTime = now,
                    endTime = now,
                    zBonId = zBon,
                )
            // Reverse bill: all amounts negated (mirrors BillServiceImpl.deleteBill). It carries
            // NO BillPromotion row — that is exactly why the query must resolve via sourceBillId.
            val reverseBill =
                db.fiscal.bill(
                    employeeId = admin.id,
                    tableSessionId = session,
                    billNumber = "SPR-2002",
                    billAmount = BigDecimal("-100.00"),
                    promotionAmount = BigDecimal("-20.00"),
                    paidAmount = BigDecimal("-80.00"),
                    tips = BigDecimal.ZERO,
                    deletedBillId = originalBill,
                    startTime = now,
                    endTime = now,
                    zBonId = zBon,
                )

            db.fiscal.orderItem(
                sessionId = session,
                productId = product.id,
                billId = originalBill,
                unitPrice = BigDecimal("100.00"),
                finalPrice = BigDecimal("100.00"),
                itemStatus = ItemStatus.PAID,
                vatId = vat19,
                takeAway = false,
            )

            db.fiscal.payment(
                billId = originalBill,
                paymentTypeId = cash.id,
                amount = BigDecimal("80.00"),
                currency = "EUR",
                paymentStatus = PaymentStatus.REFUNDED,
                paymentTime = now,
                refundTime = now,
                refundedBillId = reverseBill,
            )

            val promotion =
                db.fiscal.promotion(
                    name = "20 EUR off bill",
                    description = null,
                    discountType = DiscountType.FIXED_AMOUNT,
                    discountValue = BigDecimal("20.00"),
                    scope = PromotionScope.BILL_WIDE,
                    targetProductId = null,
                    isMultiUse = false,
                    validFrom = now,
                    validUntil = null,
                    isActive = true,
                    createdBy = admin.id,
                    createdAt = now,
                )
            // BILL_WIDE: orderItem left null so the aggregate apportions across the item VAT rates.
            db.fiscal.billPromotion(
                billId = originalBill,
                promotionId = promotion,
                orderItemId = null,
                deductedAmount = BigDecimal("20.00"),
                appliedBy = admin.id,
                appliedAt = now,
            )

            // businesscases.csv Rabatt GV_TYP aggregate must net to zero after full storno.
            val businessCases =
                listOf(db.seed.zBonRecord(zBon)).let { zBons ->
                    service.generateBusinessCases(period = db.seed.dsfinvkPeriodOf(zBons.map { it.id }), zBons = zBons, cashRegisterId = "SN-1")
                }
            val rabattRows = businessCases.filter { it.gvTyp == DsfinvkExportDto.BusinessCaseTypes.RABATT }
            val netRabatt = rabattRows.sumOf { BigDecimal(it.zUmsBrutto) }
            assertEquals(
                0,
                netRabatt.compareTo(BigDecimal.ZERO),
                "storno must net the Rabatt aggregate to zero; got $netRabatt from $rabattRows",
            )
        }
}
