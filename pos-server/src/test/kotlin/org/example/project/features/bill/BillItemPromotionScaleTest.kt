package org.example.project.features.bill

import kotlinx.coroutines.runBlocking
import org.example.project.core.domain.dto.bill.BillDto
import org.example.project.core.domain.dto.payment.PaymentDto
import org.example.project.core.domain.dto.promotion.PromotionDto
import org.example.project.core.domain.enums.promotion.DiscountType
import org.example.project.core.domain.enums.promotion.PromotionScope
import org.example.project.features.bill.data.service.BillNumberTracker
import org.example.project.features.bill.domain.service.BillService
import org.example.project.features.bill.mapper.forSale
import org.example.project.testutils.seed.decimal
import org.example.project.testutils.seed.sales.billRepositories
import org.example.project.testutils.seed.sales.orderLine
import org.example.project.testutils.seed.sales.promotion
import org.example.project.testutils.seed.terminal
import org.example.project.testutils.seed.testDbApp
import org.example.project.utils.builder.KassenbelegInput
import org.example.project.utils.builder.ProcessDataBuilder
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import org.koin.core.context.GlobalContext
import java.math.BigDecimal
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * TSER-3 regression guard: an `ITEM_SPECIFIC` PERCENTAGE promotion deduction must be a
 * scale-2 (penny) amount.
 *
 * A promotion deduction is a **terminal** monetary amount — it lands verbatim on the printed
 * Beleg, in `BillPromotion.deductedAmount`, and via `groupTotal -= deduction` in a signed
 * `BillVatDetail` bucket (`bill_vat_detail.total_amount` is `decimal(19,4)`, so a sub-cent
 * really does persist). `ProcessDataBuilder.fmtAmount` truncates (`RoundingMode.DOWN`, Anhang I:
 * „alle anderen Dezimalstellen werden ggf. abgeschnitten"), so a scale-4 deduction leaves a
 * sub-cent residue that the truncation silently drops — `Σ Umsatz` then lands a cent **below**
 * `Σ Zahlung` in the signed Kassenbeleg-V1, a permanent Anhang I p.116 violation. Neither the
 * `Σ vatDetails == paidAmount` guard (BillServiceImpl step 8) nor the payment-total guard
 * (step 5) catches it: both use scale-blind `compareTo`.
 *
 * Fixture (deliberately payment-stable, so the SAME bill exercises pre- and post-fix):
 * ```
 *   item A  10.12 @19 %  −5 % → 0.5060      item B  30.08 @7 %  −5 % → 1.5040
 *   Σ deduction 2.0100 at scale 4  ==  0.51 + 1.50 = 2.01 at scale 2
 *   → billAmount 40.20, promotion 2.01, paid 38.19 both before AND after the fix
 * ```
 * The two scale-4 residues (+0.0060 / +0.0040) sum to a whole cent, so the aggregate guards pass
 * either way; but they round in OPPOSITE directions under HALF_UP, so the payment total is
 * unchanged while the per-group buckets are not:
 * ```
 *   pre-fix  19 %: 10.12 − 0.5060 = 9.6140   7 %: 30.08 − 1.5040 = 28.5760   (Σ 38.1900 ✓ guard)
 *            fmtAmount DOWN       → 9.61  +  28.57  =  38.18  ≠  38.19 paid   ✗ UNBALANCED
 *   post-fix 19 %: 10.12 − 0.51   = 9.61     7 %: 30.08 − 1.50   = 28.58      (Σ 38.19   ✓ guard)
 *            fmtAmount DOWN       → 9.61  +  28.58  =  38.19  ==  38.19 paid  ✓ BALANCED
 * ```
 * This is the same `setScale(4)` call site flagged as carried finding C3 (two ITEM_SPECIFIC
 * PERCENTAGE deductions in different VAT groups whose residues cancel, leaving each group's
 * gross sub-cent for `ZBonServiceImpl` to round independently) — fixing it here closes that at
 * the source, so no VAT group can carry a sub-cent gross in the first place.
 *
 * `BILL_WIDE` percentage deductions round the same way (scale 2, HALF_UP); see
 * [BillWidePromotionRoundingTest].
 *
 * On TestDb (step 5 S4e): the Kassenbeleg is built from the stored records (`KassenbelegInput.forSale`, what the
 * bill signer builds from) instead of the entity overload of `ProcessDataBuilder.build`; rows are read with SQL.
 */
@Tag("testdb")
@DisplayName("ITEM_SPECIFIC percentage promotion deduction scale (TSER-3)")
class BillItemPromotionScaleTest {
    private val deviceId = "item-promo-scale-device"

    @AfterEach
    fun resetBillNumberTracker() = BillNumberTracker.clearAll()

    @Test
    fun `two ITEM_SPECIFIC percentage promos across rates keep signed buckets == payment (TSER-3)`() =
        testDbApp(
            setupData = { db ->
                val seed = db.seed
                val admin = seed.admin(employeeNumber = "IPS_ADM", username = "ips_adm")
                val vats = seed.defaultVatRates()
                val vat19 = vats[0]
                val vat7 = vats[1]
                val cash = seed.paymentType("Cash_IPS", isCash = true)
                val tws = seed.tableWithSession("IPSPROMO", owner = admin.id)
                val category = seed.category("IPS Cat")
                val productA = seed.product(category.id, "IPS A", "IPS_A", "10.1200")
                val productB = seed.product(category.id, "IPS B", "IPS_B", "30.0800")
                seed.terminal(deviceId, "TERM-ITEM-PROMO-SCALE")

                val itemA = seed.orderLine(tws.sessionId, productA.id, vat19, "10.12")
                val itemB = seed.orderLine(tws.sessionId, productB.id, vat7, "30.08")

                fun promoFor(
                    target: Long,
                    name: String,
                ) = seed.promotion(name, DiscountType.PERCENTAGE, "5", PromotionScope.ITEM_SPECIFIC, admin.id, targetProductId = target)
                val promoA = promoFor(productA.id, "5% off A")
                val promoB = promoFor(productB.id, "5% off B")

                val billService = GlobalContext.get().get<BillService>()
                val response =
                    runBlocking {
                        billService.createBill(
                            employeeId = admin.id.toString(),
                            deviceId = deviceId,
                            request =
                                BillDto.CreateBillRequestDto(
                                    tableSessionId = tws.sessionId,
                                    orderItems = listOf(itemA, itemB),
                                    billAmount = "40.20",
                                    tips = "0.00",
                                    payments =
                                        listOf(
                                            PaymentDto.PaymentRequest(amount = "38.19", paymentTypeId = cash.id),
                                        ),
                                    promotions =
                                        listOf(
                                            PromotionDto.PromotionApplyRequestDto(promotionId = promoA, orderItemId = itemA),
                                            PromotionDto.PromotionApplyRequestDto(promotionId = promoB, orderItemId = itemB),
                                        ),
                                ),
                        )
                    }
                val billId = response.billId

                // Anhang I mandates truncation to EXACTLY two decimals, so assert the exact
                // signed string — a substring check would not catch the dropped sub-cent.
                val repositories = seed.billRepositories()
                val processData =
                    seed.read {
                        ProcessDataBuilder.buildKassenbeleg(
                            KassenbelegInput.forSale(
                                bill = repositories.bills.findRecord(billId)!!,
                                vat = repositories.vatDetails.byBill(billId),
                                payments = repositories.payments.byBill(billId),
                            ),
                        )
                    }
                assertEquals(
                    "Beleg^9.61_28.58_0.00_0.00_0.00^38.19:Bar",
                    processData,
                    "signed Kassenbeleg-V1 must balance (Σ Umsatz == Σ Zahlung) after fmtAmount's " +
                        "DOWN truncation; a scale-4 ITEM_SPECIFIC deduction drops a sub-cent and " +
                        "yields 9.61_28.57 = 38.18 against a 38.19 payment",
                )

                // Every signed bucket must be free of sub-cent residue by construction, so
                // fmtAmount's DOWN and the receipt's HALF_UP agree on every surface.
                db.sql.rows("SELECT total_amount FROM bill_vat_detail WHERE bill_id = ?", billId).forEach {
                    val total = it.decimal("total_amount")
                    assertTrue(total.stripTrailingZeros().scale() <= 2, "BillVatDetail must carry no sub-cent; got ${total.toPlainString()}")
                }

                // The deduction is terminal — the audit row the Beleg and the export both read
                // must itself be a penny amount.
                db.sql.rows("SELECT deducted_amount FROM bill_promotion WHERE bill_id = ?", billId).forEach {
                    val deducted = it.decimal("deducted_amount")
                    assertTrue(
                        deducted.stripTrailingZeros().scale() <= 2,
                        "BillPromotion.deductedAmount must be a penny amount; got " + deducted.toPlainString(),
                    )
                }

                val promotionAmount =
                    db.sql
                        .rows("SELECT promotion_amount FROM bill WHERE id = ?", billId)
                        .single()
                        .decimal("promotion_amount")
                assertEquals(
                    0,
                    promotionAmount.compareTo(BigDecimal("2.01")),
                    "sanity: Σ deduction is 2.01 at BOTH scales, so the payment total is " +
                        "unchanged by the fix; got ${promotionAmount.toPlainString()}",
                )
            },
        ) { _, _ -> }
}
