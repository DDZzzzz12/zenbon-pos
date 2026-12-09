package org.example.project.features.dsfinvk.data.service

import org.example.project.core.domain.dto.dsfinvk.DsfinvkExportDto
import org.example.project.core.domain.enums.bill.TipRecipient
import org.example.project.features.dsfinvk.data.service.DsfinvkFormatting.formatDateTime
import org.example.project.features.dsfinvk.data.service.DsfinvkLineItemRows.chargedUnitPrice
import org.example.project.features.dsfinvk.data.service.DsfinvkLineItemRows.determineGvName
import org.example.project.features.dsfinvk.data.service.DsfinvkLineItemRows.determineGvTyp
import org.example.project.features.dsfinvk.data.service.DsfinvkLineItemRows.discountRabattAmount
import org.example.project.features.dsfinvk.data.service.DsfinvkLineItemRows.promotionTargetOf
import org.example.project.features.dsfinvk.data.service.DsfinvkLineItemRows.sourceItemsOf
import org.example.project.features.dsfinvk.data.service.DsfinvkLineItemRows.sourcePromotionsOf
import org.example.project.features.dsfinvk.data.service.DsfinvkPaymentRows.clearingLineAmount
import org.example.project.features.dsfinvk.data.service.DsfinvkPaymentRows.receivableTenderTotal
import org.example.project.features.dsfinvk.data.service.DsfinvkPaymentRows.sourceRedemptionsOf
import org.example.project.features.dsfinvk.data.service.DsfinvkPeriodLookups.originalOf
import org.example.project.features.dsfinvk.data.service.DsfinvkPeriodLookups.productOf
import org.example.project.features.dsfinvk.data.service.DsfinvkPeriodLookups.vatDetailsOf
import org.example.project.features.dsfinvk.data.service.DsfinvkVatRows.apportionOwnerTip
import org.example.project.features.dsfinvk.data.service.DsfinvkVatRows.roundVatTriple
import org.example.project.features.zBon.domain.models.ZBonRecord
import org.example.project.utils.PromotionApportionment
import org.example.project.utils.formatter.toDecimalString
import org.example.project.utils.toBigDecimal
import java.math.BigDecimal
import java.math.RoundingMode

/**
 * The DSFinV-K `businesscases.csv` (Z_GV_Typ) rows of the bills.
 *
 * Split out of [DsfinvkExportServiceImpl]; the members are moved verbatim.
 */
internal object DsfinvkBusinessCaseRows {
    /**
     * Generates businesscases.csv row DTOs from Z-reports using ZGvTypRowDto.
     *
     * Aggregates line items by GV_TYP (business case type) for each Z-Bon,
     * calculating totals for each business case category.
     */
    internal fun generateBusinessCases(
        period: DsfinvkPeriod,
        zBons: List<ZBonRecord>,
        cashRegisterId: String,
        /** The period's bills with their tenders ([DsfinvkBill.of]); the export passes the ones it already built. */
        bills: List<DsfinvkBill> = DsfinvkBill.of(period),
    ): List<DsfinvkExportDto.ZGvTypRowDto> {
        val result = mutableListOf<DsfinvkExportDto.ZGvTypRowDto>()
        val billsByZBon = bills.groupBy { it.bill.zbonId }

        zBons.forEach { zBon ->
            // All bills of the closing EXCEPT training, in id order: AVTraining Vorgänge „haben keine
            // Auswirkungen auf den Kassenabschluss" (Anhang B, audit H6) — they stay in the
            // Einzelaufzeichnung as BON_TYP=AVTraining but never aggregate.
            val bills = billsByZBon[zBon.id].orEmpty().filter { !it.bill.isTraining }

            // Aggregate data by GV_TYP and UST_SCHLUESSEL
            data class AggregateKey(
                val gvTyp: String,
                val ustSchluessel: Int,
            )
            val aggregates = mutableMapOf<AggregateKey, BusinessCaseAggregate>()

            bills.forEach { tendered ->
                val bill = tendered.bill
                val isStorno = tendered.isStorno
                val orderItems = sourceItemsOf(period, bill)
                // F43: this bill's taxed rows sum per UST_SCHLUESSEL to its STORED BillVatDetail net, the
                // rows transactions_vat and the Z-Bon VatGroup read. A storno reads the original's rows,
                // negated, exactly as generateBonkopfUst does.
                val vatSource = if (isStorno) originalOf(period, bill) else bill
                val storedNetByKey =
                    vatDetailsOf(period, vatSource)
                        .groupBy { DsfinvkExportDto.VatKeyMapping.getVatKey(it.vatRate.toBigDecimal().toDouble()) }
                        .mapValues { (_, rows) ->
                            val net = rows.fold(BigDecimal.ZERO) { acc, row -> acc + row.netAmount.toBigDecimal() }
                            if (isStorno) net.negate() else net
                        }
                val billNetting = BillVatNetting<AggregateKey>(storedNetByKey)

                orderItems.forEach { item ->
                    val gvTyp = determineGvTyp(productOf(period, item))
                    val originalPrice = chargedUnitPrice(period, item)
                    val finalPrice = item.finalPrice.toBigDecimal()
                    val hasDiscount = item.discount.toBigDecimal() < BigDecimal.ONE

                    // Calculate VAT for this item
                    val vatRate = item.vatRate.toBigDecimal()
                    val ustSchluessel = DsfinvkExportDto.VatKeyMapping.getVatKey(vatRate.toDouble())
                    val grossAmount = if (hasDiscount) originalPrice else finalPrice

                    // For storno: negate amounts
                    val sign = if (isStorno) BigDecimal.ONE.negate() else BigDecimal.ONE

                    // Add to main GV_TYP aggregate. Umsatz-family (rate-carrying revenue: Umsatz,
                    // Pfand, PfandRueckzahlung, MehrzweckgutscheinKauf) rows contribute only gross
                    // here. Their net is the bill's STORED BillVatDetail net minus the bill's other
                    // taxed rows, split by billNetting (F43). Summing per-item nets drifted (round-3
                    // INV-F6), and so did netting the whole closing's gross once (F43).
                    val key = AggregateKey(gvTyp, ustSchluessel)
                    val aggregate = aggregates.getOrPut(key) { BusinessCaseAggregate() }
                    aggregate.brutto += grossAmount * sign
                    billNetting.addRevenue(key, ustSchluessel, vatRate, grossAmount * sign)

                    // If a Rabatt row is due, add its aggregate. Same ONE shared predicate as
                    // lines.csv/lines_vat (round-4 BPOS-1) — this producer used to require
                    // `> 0`, so it silently disagreed with both of them.
                    val discountAmount = discountRabattAmount(period, item)
                    if (discountAmount != null) {
                        val discountKey = AggregateKey(DsfinvkExportDto.BusinessCaseTypes.RABATT, ustSchluessel)
                        val discountAggregate = aggregates.getOrPut(discountKey) { BusinessCaseAggregate() }
                        val discountNet = discountAmount.divide(BigDecimal.ONE + vatRate, 2, RoundingMode.HALF_UP)
                        val discountVat = discountAmount - discountNet
                        // Normal: negative discount; Storno: positive (reversing)
                        discountAggregate.brutto -= discountAmount * sign
                        discountAggregate.netto -= discountNet * sign
                        discountAggregate.ust -= discountVat * sign
                        billNetting.addFixed(ustSchluessel, -discountAmount * sign, -discountNet * sign)
                    }
                }

                // Handle voucher redemptions (queried through payments). A redemption a Storno
                // reversed (stamped reversedByBill) is NOT a business case of the closing — its
                // money did not stay redeemed, so the original and its Storno both leave it out
                // (audit KABS-7).
                val voucherRedemptions =
                    sourceRedemptionsOf(period, bill)
                        .filter { it.reversedByBillId == null }
                if (voucherRedemptions.isNotEmpty()) {
                    // key 5 = "Nicht steuerbar", not "steuerfrei"/key 6
                    val voucherKey = AggregateKey(DsfinvkExportDto.BusinessCaseTypes.MEHRZWECKGUTSCHEIN_EINLOESUNG, 5)
                    val voucherAggregate = aggregates.getOrPut(voucherKey) { BusinessCaseAggregate() }
                    // For storno: negate, mirroring the discount aggregate `sign` above — otherwise the
                    // reverse bill re-aggregates the original's redemption with the same sign
                    // and the GV_TYP total doubles instead of netting to zero.
                    val voucherSign = if (isStorno) BigDecimal.ONE.negate() else BigDecimal.ONE
                    voucherRedemptions.forEach { redemption ->
                        // Multi-purpose voucher redemption - no VAT effect (VAT was applied to original items)
                        voucherAggregate.brutto -= redemption.redeemAmount.toBigDecimal() * voucherSign
                        voucherAggregate.netto -= redemption.redeemAmount.toBigDecimal() * voucherSign
                        // No VAT for voucher redemption
                    }
                }

                // Handle promotional deductions under Rabatt aggregate
                val promoSign = if (isStorno) BigDecimal.ONE.negate() else BigDecimal.ONE
                // Round-3 KABS-2: resolve promos on the ORIGINAL bill for a storno (reverse bills have no
                // BillPromotion rows) — mirrors the voucher block's source bill; promoSign then nets it.
                val billPromotions = sourcePromotionsOf(period, bill)
                billPromotions.forEach { billPromotion ->
                    if (billPromotion.orderItemId != null) {
                        // ITEM_SPECIFIC: use target item's VAT key
                        val targetItem = promotionTargetOf(period, billPromotion)
                        val vatRate = targetItem.vatRate.toBigDecimal()
                        val ustSchluessel = DsfinvkExportDto.VatKeyMapping.getVatKey(vatRate.toDouble())
                        val deducted = billPromotion.deductedAmount.toBigDecimal()
                        val deductedNet = deducted.divide(BigDecimal.ONE + vatRate, 2, RoundingMode.HALF_UP)
                        val deductedVat = deducted - deductedNet

                        val promoKey = AggregateKey(DsfinvkExportDto.BusinessCaseTypes.RABATT, ustSchluessel)
                        val promoAggregate = aggregates.getOrPut(promoKey) { BusinessCaseAggregate() }
                        // Normal: negative discount; Storno: positive (reversing)
                        promoAggregate.brutto -= deducted * promoSign
                        promoAggregate.netto -= deductedNet * promoSign
                        promoAggregate.ust -= deductedVat * promoSign
                        billNetting.addFixed(ustSchluessel, -deducted * promoSign, -deductedNet * promoSign)
                    } else {
                        // BILL_WIDE: distribute with the SAME penny-exact largest-remainder split as
                        // BillServiceImpl / generateLineVats (net at scale 2), so Σ shares == deducted
                        // and the Rabatt aggregate lines up per rate (RA-1).
                        val deducted = billPromotion.deductedAmount.toBigDecimal()
                        val vatGroups = orderItems.groupBy { it.vatRate.toBigDecimal() }
                        val weightsByRate =
                            vatGroups.mapValues { (_, items) ->
                                items.fold(BigDecimal.ZERO) { acc, it -> acc + it.finalPrice.toBigDecimal() }
                            }
                        val shareByRate = PromotionApportionment.apportion(deducted, weightsByRate)

                        vatGroups.forEach vatLoop@{ (vatRate, items) ->
                            val groupGross = weightsByRate.getValue(vatRate)
                            val share = shareByRate[vatRate] ?: BigDecimal.ZERO
                            if (groupGross.compareTo(BigDecimal.ZERO) == 0 || share.compareTo(BigDecimal.ZERO) == 0) return@vatLoop

                            val shareNet = share.divide(BigDecimal.ONE + vatRate, 2, RoundingMode.HALF_UP)
                            val shareVat = share - shareNet
                            val ustSchluessel = DsfinvkExportDto.VatKeyMapping.getVatKey(vatRate.toDouble())

                            val promoKey = AggregateKey(DsfinvkExportDto.BusinessCaseTypes.RABATT, ustSchluessel)
                            val promoAggregate = aggregates.getOrPut(promoKey) { BusinessCaseAggregate() }
                            promoAggregate.brutto -= share * promoSign
                            promoAggregate.netto -= shareNet * promoSign
                            promoAggregate.ust -= shareVat * promoSign
                            billNetting.addFixed(ustSchluessel, -share * promoSign, -shareNet * promoSign)
                        }
                    }
                }

                aggregateReceivableBusinessCases(tendered) { gvTyp, amount ->
                    val receivableAggregate =
                        aggregates.getOrPut(AggregateKey(gvTyp, DsfinvkExportDto.VatKeyMapping.NICHT_STEUERBAR)) {
                            BusinessCaseAggregate()
                        }
                    receivableAggregate.brutto += amount
                    receivableAggregate.netto += amount
                    // Key 5, no USt: under Soll the VAT sits on the real-key Umsatz rows (spec §5.4).
                }

                // Handle tips (TrinkgeldAN for employee, TrinkgeldAG for owner/employer).
                // bill.tips is already sign-flipped on a storno reverse bill (mirrors billAmount/
                // discountAmount/promotionAmount — see BillServiceImpl.deleteBill), so booking it
                // unconditionally on sign (not gated on `!isStorno`) makes a full reversal net the
                // aggregate back to zero, the same way items/vouchers/promotions already do (H3).
                val tipAmount = bill.tips.toBigDecimal()
                if (tipAmount.compareTo(BigDecimal.ZERO) != 0) {
                    when (bill.tipRecipient) {
                        TipRecipient.EMPLOYEE -> {
                            // TrinkgeldAN: non-taxable (durchlaufender Posten) -> key-5, no VAT.
                            val tipKey = AggregateKey(DsfinvkExportDto.BusinessCaseTypes.TRINKGELD_AN, 5)
                            val tipAggregate = aggregates.getOrPut(tipKey) { BusinessCaseAggregate() }
                            tipAggregate.brutto += tipAmount
                            tipAggregate.netto += tipAmount
                            // No VAT on an employee tip.
                        }
                        TipRecipient.OWNER -> {
                            // TrinkgeldAG: taxable -> apportion across the item VAT rates, matching
                            // BillVatDetail (and so transactions_vat) per UST_SCHLUESSEL.
                            apportionOwnerTip(orderItems, tipAmount, billPromotions).forEach { share ->
                                val tipKey =
                                    AggregateKey(
                                        DsfinvkExportDto.BusinessCaseTypes.TRINKGELD_AG,
                                        share.ustSchluessel,
                                    )
                                val tipAggregate = aggregates.getOrPut(tipKey) { BusinessCaseAggregate() }
                                tipAggregate.brutto += share.gross
                                tipAggregate.netto += share.net
                                tipAggregate.ust += share.vat
                                billNetting.addFixed(share.ustSchluessel, share.gross, share.net)
                            }
                        }
                    }
                }

                // F43: book this bill's revenue nets, split from its stored BillVatDetail net per key,
                // so Σ businesscases per key equals Σ BillVatDetail (transactions_vat, Z-Bon VatGroup).
                billNetting.revenueNets().forEach { (key, net) ->
                    val aggregate = aggregates.getValue(key)
                    aggregate.netto += net
                }
            }

            // Create result rows for each GV_TYP aggregate
            aggregates.forEach { (key, aggregate) ->
                if (aggregate.brutto != BigDecimal.ZERO) {
                    // Every aggregate's netto is now a sum of per-bill scale-2 nets (revenue rows via
                    // billNetting, F43), so emission is the same Σ-then-round for all of them;
                    // ust = brutto − netto. Gross is unchanged (Σ grossAmount rounded to scale 2).
                    val (rBrutto, rNetto, rUst) = roundVatTriple(aggregate.brutto, aggregate.netto, aggregate.ust)
                    result.add(
                        DsfinvkExportDto.ZGvTypRowDto(
                            zKasseId = cashRegisterId,
                            zErstellung = formatDateTime(zBon.createdAt),
                            zNr = zBon.zbonNummer,
                            gvTyp = key.gvTyp,
                            gvName = determineGvName(key.gvTyp),
                            agenturId = null,
                            ustSchluessel = key.ustSchluessel,
                            zUmsBrutto = rBrutto.toDecimalString(),
                            zUmsNetto = rNetto.toDecimalString(),
                            zUst = rUst.toDecimalString(),
                        ),
                    )
                }
            }
        }

        return result
    }

    /**
     * Helper class for aggregating business case amounts.
     */
    private class BusinessCaseAggregate {
        var brutto: BigDecimal = BigDecimal.ZERO
        var netto: BigDecimal = BigDecimal.ZERO
        var ust: BigDecimal = BigDecimal.ZERO
    }

    /**
     * T9-5: the businesscases twins of the two receivable GV lines lines.csv emits — the negative
     * Forderungsentstehung balancing line (the deferred gross) and the positive Forderungsauflösung
     * line of a clearing. Both sit at key 5 with zero USt, signed exactly as the Bonpos rows are, so
     * businesscases reconciles with lines_vat per (Z_NR, GV_TYP, UST_SCHLUESSEL). Before this,
     * `generateBusinessCases` had no branch for either, and a closing holding only clearings
     * produced no businesscases rows at all.
     */
    private fun aggregateReceivableBusinessCases(
        bill: DsfinvkBill,
        add: (gvTyp: String, amount: BigDecimal) -> Unit,
    ) {
        val receivable = receivableTenderTotal(bill)
        if (receivable.signum() != 0) {
            add(DsfinvkExportDto.BusinessCaseTypes.FORDERUNGSENTSTEHUNG, receivable.negate())
        }
        clearingLineAmount(bill.bill)?.let { add(DsfinvkExportDto.BusinessCaseTypes.FORDERUNGSAUFLOESUNG, it) }
    }
}
