package org.example.project.features.dsfinvk.data.service

import org.example.project.core.domain.dto.dsfinvk.DsfinvkExportDto
import org.example.project.core.domain.enums.bill.TipRecipient
import org.example.project.export.dsfinvk.builder.KassenbuchDsfinvkMapping
import org.example.project.export.dsfinvk.builder.KassenbuchTaxClassifier
import org.example.project.features.bill.domain.models.BillPromotionRecord
import org.example.project.features.dsfinvk.data.service.DsfinvkBonIds.bonIdForBill
import org.example.project.features.dsfinvk.data.service.DsfinvkBonIds.bonIdForCancellationBatch
import org.example.project.features.dsfinvk.data.service.DsfinvkBonIds.bonIdForOrder
import org.example.project.features.dsfinvk.data.service.DsfinvkBonIds.cancellationBatchKey
import org.example.project.features.dsfinvk.data.service.DsfinvkFormatting.formatDateTime
import org.example.project.features.dsfinvk.data.service.DsfinvkKassenbuchRows.appendKassenbuchBonkopfUst
import org.example.project.features.dsfinvk.data.service.DsfinvkLineItemRows.billWidePromotionShares
import org.example.project.features.dsfinvk.data.service.DsfinvkLineItemRows.chargedUnitPrice
import org.example.project.features.dsfinvk.data.service.DsfinvkLineItemRows.discountRabattAmount
import org.example.project.features.dsfinvk.data.service.DsfinvkLineItemRows.sourceItemsOf
import org.example.project.features.dsfinvk.data.service.DsfinvkLineItemRows.sourcePromotionsOf
import org.example.project.features.dsfinvk.data.service.DsfinvkPaymentRows.clearingLineAmount
import org.example.project.features.dsfinvk.data.service.DsfinvkPaymentRows.receivableTenderTotal
import org.example.project.features.dsfinvk.data.service.DsfinvkPaymentRows.redemptionsForBeleg
import org.example.project.features.dsfinvk.data.service.DsfinvkPaymentRows.voucherTenderTotal
import org.example.project.features.dsfinvk.data.service.DsfinvkPeriodLookups.cancellationClosingFor
import org.example.project.features.dsfinvk.data.service.DsfinvkPeriodLookups.kassenbuchClosingFor
import org.example.project.features.dsfinvk.data.service.DsfinvkPeriodLookups.orderClosingFor
import org.example.project.features.dsfinvk.data.service.DsfinvkPeriodLookups.originalOf
import org.example.project.features.dsfinvk.data.service.DsfinvkPeriodLookups.vatDetailsOf
import org.example.project.features.order.domain.models.OrderItemRecord
import org.example.project.features.zBon.domain.models.ZBonRecord
import org.example.project.utils.NonTaxableTipCarrier
import org.example.project.utils.OwnerTipApportionment
import org.example.project.utils.OwnerTipBasis
import org.example.project.utils.PromotionApportionment
import org.example.project.utils.formatter.toDecimalString
import org.example.project.utils.toBigDecimal
import java.math.BigDecimal
import java.math.RoundingMode

/**
 * The DSFinV-K `lines_vat.csv` and `transactions_vat.csv` (Bonpos_USt, Bonkopf_USt) rows and their rounding.
 *
 * Split out of [DsfinvkExportServiceImpl]; the members are moved verbatim.
 */
internal object DsfinvkVatRows {
    /**
     * Generates lines_vat.csv row DTOs from bill VAT details using BonposUstRowDto.
     */
    internal fun generateLineVats(
        period: DsfinvkPeriod,
        bills: List<DsfinvkBill>,
        zBons: List<ZBonRecord>,
        cashRegisterId: String,
        plans: Map<Long, org.example.project.export.dsfinvk.builder.BonposLinePlan>,
    ): List<DsfinvkExportDto.BonposUstRowDto> = generateLineVatsInternal(period, bills, zBons, cashRegisterId, plans)

    private fun generateLineVatsInternal(
        period: DsfinvkPeriod,
        bills: List<DsfinvkBill>,
        zBons: List<ZBonRecord>,
        cashRegisterId: String,
        plans: Map<Long, org.example.project.export.dsfinvk.builder.BonposLinePlan>,
    ): List<DsfinvkExportDto.BonposUstRowDto> {
        val zBonMap = zBons.associateBy { it.id }
        val result = mutableListOf<DsfinvkExportDto.BonposUstRowDto>()

        bills.forEach { tendered ->
            val bill = tendered.bill
            val zBon = zBonMap[bill.zbonId]
            val billId = bill.id

            // For storno: use original bill's items. Reverse bills carry no BillPromotion / voucher rows either —
            // both are resolved on the ORIGINAL bill (mirrors generateLineItems); sign-flips below net them.
            val isBillStorno = tendered.isStorno
            val orderItems = sourceItemsOf(period, bill)

            // POS_ZEILE comes exclusively from the lines.csv numbering authority (H11) —
            // this producer runs NO counter of its own anymore.
            val plan = plans.getValue(billId)

            // 4c-2c: the lines_vat twin of the Forderungsauflösung line — one key-5 row so every
            // lines_vat row keeps a transactions_vat parent (invariant 15) and Σ per key agrees.
            clearingLineAmount(bill)?.let { clearedAmount ->
                result.add(
                    DsfinvkExportDto.BonposUstRowDto(
                        zKasseId = cashRegisterId,
                        zErstellung = zBon?.let { z -> formatDateTime(z.createdAt) } ?: "",
                        zNr = zBon?.zbonNummer ?: 0L,
                        bonId = bonIdForBill(billId),
                        posZeile = plan.clearingPos().toString(),
                        ustSchluessel = DsfinvkExportDto.VatKeyMapping.NICHT_STEUERBAR,
                        posBrutto = clearedAmount.toDecimalString(),
                        posNetto = clearedAmount.toDecimalString(),
                        posUst = "0.00",
                    ),
                )
            }

            // T9-5: the lines_vat twin of the Forderungsentstehung line — key 5, zero USt, the
            // NEGATIVE deferred gross at the POS_ZEILE lines.csv recorded. Without it Σ lines_vat
            // fell short of UMS_BRUTTO by the receivable share, and the Bonpos line had no
            // Bonpos_USt child at all.
            val receivableLineTotal = receivableTenderTotal(tendered)
            if (receivableLineTotal.signum() != 0) {
                result.add(
                    DsfinvkExportDto.BonposUstRowDto(
                        zKasseId = cashRegisterId,
                        zErstellung = zBon?.let { z -> formatDateTime(z.createdAt) } ?: "",
                        zNr = zBon?.zbonNummer ?: 0L,
                        bonId = bonIdForBill(billId),
                        posZeile = plan.receivablePos().toString(),
                        ustSchluessel = DsfinvkExportDto.VatKeyMapping.NICHT_STEUERBAR,
                        posBrutto = receivableLineTotal.negate().toDecimalString(),
                        posNetto = receivableLineTotal.negate().toDecimalString(),
                        posUst = "0.00",
                    ),
                )
            }

            // VAT entries for promotion Rabatt lines are queried early so an ITEM_SPECIFIC
            // promo's Rabatt row can be folded into the SAME per-rate group-residual pass as its
            // target item's own row(s), below. BILL_WIDE promotions keep their own (already
            // correct) group-residual pass, unchanged, later in this function.
            // Round-3 KABS-2b: resolve on sourceBillId so a storno's reversing Rabatt VAT rows are
            // emitted (reverse bills have no BillPromotion rows) — Σ lines_vat then nets per key.
            val billPromotions = sourcePromotionsOf(period, bill)
            val itemSpecificPromotionsByItemId =
                billPromotions
                    .filter { it.orderItemId != null }
                    .groupBy { it.orderItemId!! }
            val billWidePromotions = billPromotions.filter { it.orderItemId == null }

            // Item / discount / item-specific-promo rows are staged here — in the NATURAL
            // (non-storno) direction — so a per-VAT-rate group residual can be applied BEFORE
            // rounding+signing. See applyLineVatGroupResidual for why (RA-1 Finding 1): rounding
            // each row's net INDEPENDENTLY (the prior behavior) can drift a cent from the
            // single-netted BillVatDetail/transactions_vat target whenever ≥2 rows share a rate.
            val pendingRows = mutableListOf<PendingLineVatRow>()

            orderItems.forEach { item ->
                val vatRate = item.vatRate.toBigDecimal()
                val finalPrice = item.finalPrice.toBigDecimal()
                val ustSchluessel = DsfinvkExportDto.VatKeyMapping.getVatKey(vatRate.toDouble())
                val hasDiscount = item.discount.toBigDecimal() < BigDecimal.ONE
                // Mirror generateLineItems (lines.csv): the item row carries the UNDISCOUNTED
                // unitPrice when a discount applies, and the separate Rabatt row below subtracts
                // the discount amount — item(unitPrice) + rabatt(-discount) = finalPrice. Using
                // item.finalPrice here directly would double-subtract the discount (H3b), since
                // the Rabatt row already accounts for it.
                val grossAmount = if (hasDiscount) chargedUnitPrice(period, item) else finalPrice
                // Round net directly to 2 decimals to mirror BillServiceImpl.createBillVat (the
                // BillVatDetail that transactions_vat reads) — dividing at scale 4 then re-rounding
                // to 2 double-rounds (e.g. 12.00 @7% -> 11.2150 -> 11.22 instead of 11.21), which
                // made lines_vat.POS_UST disagree with transactions_vat.BON_UST by a cent per key.
                val netAmount = grossAmount.divide(BigDecimal.ONE + vatRate, 2, RoundingMode.HALF_UP)

                pendingRows.add(PendingLineVatRow(vatRate, ustSchluessel, grossAmount, netAmount, plan.itemPos(item.id)))

                // If a Rabatt row is due, account for its VAT. The verdict comes from the ONE
                // shared predicate lines.csv uses (round-4 BPOS-1) — this producer previously
                // compared the RAW difference and so could ask BonposLinePlan for a POS_ZEILE
                // lines.csv never recorded, aborting the entire export.
                val discountGross = discountRabattAmount(period, item)
                if (discountGross != null) {
                    // Rabatt NET as the RESIDUAL of this item's own single-netted total so
                    // item_net + rabatt_net == round(finalPrice/rate, 2) for THIS item — the
                    // group-residual pass below then corrects the group's TOTAL against the
                    // single-netted BillVatDetail, absorbing any remaining cross-item drift
                    // (RA-1 Finding 1). `netAmount` above is the item row's net
                    // (round(unitPrice/rate, 2)).
                    val netFinal = finalPrice.divide(BigDecimal.ONE + vatRate, 2, RoundingMode.HALF_UP)
                    val discountNetResidual = netFinal - netAmount
                    pendingRows.add(
                        PendingLineVatRow(
                            vatRate,
                            ustSchluessel,
                            discountGross.negate(),
                            discountNetResidual,
                            plan.discountPos(item.id),
                        ),
                    )
                }

                // Item-specific promotions targeting THIS item — folded into the same per-rate
                // group-residual pass (see above); BILL_WIDE promotions are handled later, unchanged.
                itemSpecificPromotionsByItemId[item.id]?.forEach { billPromotion ->
                    val deducted = billPromotion.deductedAmount.toBigDecimal()
                    // Rabatt NET as the RESIDUAL of this item's own single-netted total: the
                    // item's running net (item row + any discount row) is round(finalPrice/rate, 2);
                    // after the promotion it must be round((finalPrice - deducted)/rate, 2) — the
                    // value BillVatDetail (transactions_vat) stores for this rate. Emitting the
                    // difference (not an independently-rounded deductedNet) keeps this item's own
                    // contribution exact; the group-residual pass below corrects the group TOTAL.
                    val netBeforePromo = finalPrice.divide(BigDecimal.ONE + vatRate, 2, RoundingMode.HALF_UP)
                    val netAfterPromo = (finalPrice - deducted).divide(BigDecimal.ONE + vatRate, 2, RoundingMode.HALF_UP)
                    val deductedNetResidual = netAfterPromo - netBeforePromo
                    pendingRows.add(
                        PendingLineVatRow(
                            vatRate,
                            ustSchluessel,
                            deducted.negate(),
                            deductedNetResidual,
                            plan.itemPromoPos(billPromotion.id),
                        ),
                    )
                }
            }

            // Correct each VAT-rate group's staged rows so their nets sum to EXACTLY the same
            // single-netted target BillServiceImpl/BillVatDetail uses — mirrors the group-residual
            // technique the BILL_WIDE promotion path (below) already applies (RA-1 Finding 1).
            applyLineVatGroupResidual(pendingRows)

            pendingRows.forEach { row ->
                val effectiveGross = if (isBillStorno) row.gross.negate() else row.gross
                val effectiveNet = if (isBillStorno) row.net.negate() else row.net
                val (rBrutto, rNetto, rUst) = roundVatTriple(effectiveGross, effectiveNet, BigDecimal.ZERO)
                result.add(
                    DsfinvkExportDto.BonposUstRowDto(
                        zKasseId = cashRegisterId,
                        zErstellung = zBon?.let { formatDateTime(it.createdAt) } ?: "",
                        zNr = zBon?.zbonNummer ?: 0L,
                        bonId = bonIdForBill(billId),
                        posZeile = row.posZeile.toString(),
                        ustSchluessel = row.ustSchluessel,
                        posBrutto = rBrutto.toDecimalString(),
                        posNetto = rNetto.toDecimalString(),
                        posUst = rUst.toDecimalString(),
                    ),
                )
            }

            // VAT entries for voucher redemption lines (the same set generateLineItems numbered)
            val voucherRedemptions = redemptionsForBeleg(period, bill)
            voucherRedemptions.forEach { redemption ->
                // Voucher redemptions are UST_SCHLUESSEL=5 "Nicht steuerbar" (not taxable — VAT
                // was already applied to the items). POS_BRUTTO carries the NEGATIVE redemption
                // amount (positive on storno), mirroring the lines.csv row for this POS_ZEILE —
                // official example V_2_3_02 Bsp. 2.2 shows key 5 / −50, never 0,00 (audit C1/BPOS-1).
                val redeemAmount = redemption.redeemAmount.toBigDecimal()
                val effectiveRedeemAmount = if (isBillStorno) redeemAmount else redeemAmount.negate()
                result.add(
                    DsfinvkExportDto.BonposUstRowDto(
                        zKasseId = cashRegisterId,
                        zErstellung = zBon?.let { formatDateTime(it.createdAt) } ?: "",
                        zNr = zBon?.zbonNummer ?: 0L,
                        bonId = bonIdForBill(billId),
                        posZeile = plan.voucherPos(redemption.id).toString(),
                        ustSchluessel = 5,
                        posBrutto = effectiveRedeemAmount.toDecimalString(),
                        posNetto = effectiveRedeemAmount.toDecimalString(),
                        posUst = "0.00",
                    ),
                )
            }

            // VAT entry for tip line — keyed off bill.tipRecipient so it reconciles with
            // transactions_vat per (BON_ID, UST_SCHLUESSEL):
            //  - EMPLOYEE (TrinkgeldAN): non-taxable -> a single key-5 "Nicht steuerbar" row. The
            //    2026-09-16 P1.1 change made BillServiceImpl write NO 0% BillVatDetail row for an
            //    employee tip, so transactions_vat can no longer source it from the VAT breakdown —
            //    generateBonkopfUst emits its own matching key-5 row (via NonTaxableTipCarrier).
            //    "A single row" is now ENFORCED rather than merely intended: a 0%-rated ITEM books
            //    at key 5 too, so such a bill has two key-5 sources, and collapseDuplicateVatKeys
            //    sums them into the one row DSFinV-K 3.1.2.1 permits.
            //  - OWNER (TrinkgeldAG): taxable -> apportioned across the item VAT rates exactly as
            //    BillServiceImpl folds it into BillVatDetail (no key-5 row).
            val tipAmount = bill.tips.toBigDecimal()
            if (tipAmount.compareTo(BigDecimal.ZERO) != 0) {
                if (bill.tipRecipient == TipRecipient.OWNER) {
                    apportionOwnerTip(orderItems, tipAmount, billPromotions).forEach { share ->
                        val (rBrutto, rNetto, rUst) = roundVatTriple(share.gross, share.net, share.vat)
                        result.add(
                            DsfinvkExportDto.BonposUstRowDto(
                                zKasseId = cashRegisterId,
                                zErstellung = zBon?.let { formatDateTime(it.createdAt) } ?: "",
                                zNr = zBon?.zbonNummer ?: 0L,
                                bonId = bonIdForBill(billId),
                                // ALL owner-tip rate rows share the ONE tip Bonpos line (H11) —
                                // one lines_vat row per UST_SCHLUESSEL of the same POS_ZEILE.
                                posZeile = plan.tipPos().toString(),
                                ustSchluessel = share.ustSchluessel,
                                posBrutto = rBrutto.toDecimalString(),
                                posNetto = rNetto.toDecimalString(),
                                posUst = rUst.toDecimalString(),
                            ),
                        )
                    }
                } else {
                    result.add(
                        DsfinvkExportDto.BonposUstRowDto(
                            zKasseId = cashRegisterId,
                            zErstellung = zBon?.let { formatDateTime(it.createdAt) } ?: "",
                            zNr = zBon?.zbonNummer ?: 0L,
                            bonId = bonIdForBill(billId),
                            posZeile = plan.tipPos().toString(),
                            ustSchluessel = 5, // Tips: "Nicht steuerbar" (not "steuerfrei"/key 6)
                            posBrutto = tipAmount.toDecimalString(),
                            posNetto = tipAmount.toDecimalString(),
                            posUst = "0.00",
                        ),
                    )
                }
            }

            // VAT entries for BILL_WIDE promotion Rabatt lines (ITEM_SPECIFIC promotions were
            // already folded into the per-rate group-residual pass above, alongside their target
            // item's own rows).
            // BILL_WIDE: distribute across VAT groups using the SAME penny-exact largest-remainder
            // split BillServiceImpl applied to the signed BillVatDetail, so the shares — and the
            // exported gross/UST — reproduce the signed values exactly and Σlines_vat.POS_BRUTTO ==
            // UMS_BRUTTO == Σtransactions_vat.BON_BRUTTO per (BON_ID, UST_SCHLUESSEL). Three points
            // must match BillServiceImpl.createBillVat's vatToTotalPrice pass exactly:
            //  - AGGREGATE all bill-wide deductions into ONE apportion call (A3-4): largest-remainder
            //    is not additive, so apportioning each promo separately then summing drifts.
            //  - Weight each rate by finalPrice MINUS its item-specific deductions (A3-3): that is the
            //    vatToTotalPrice base BillServiceImpl apportions over; RAW finalPrice gave different
            //    shares once an item-specific promo shared the bill.
            //  - Net the Rabatt residual against the GROUP-netted value round(groupGross/(1+rate), 2)
            //    the item-side rows actually sum to (A3-1) — the item rows were group-residual-
            //    corrected to that single-netted target, so a naive Σround(finalPrice_i/(1+rate))
            //    was a cent off whenever ≥2 rows shared the rate.
            // Weights + shares come from the SAME helper lines.csv used to emit its
            // aggregated per-rate Rabatt lines — identical rows, identical POS_ZEILE (H11).
            val (weightsByRate, shareByRate) = billWidePromotionShares(orderItems, billPromotions)
            val billWideDeduction = billWidePromotions.fold(BigDecimal.ZERO) { acc, p -> acc + p.deductedAmount.toBigDecimal() }
            if (billWideDeduction.compareTo(BigDecimal.ZERO) != 0) {
                weightsByRate.keys.forEach { vatRate ->
                    val groupGross = weightsByRate.getValue(vatRate)
                    val share = shareByRate[vatRate] ?: BigDecimal.ZERO
                    if (groupGross.compareTo(BigDecimal.ZERO) == 0 || share.compareTo(BigDecimal.ZERO) == 0) return@forEach

                    val itemNetSum = groupGross.divide(BigDecimal.ONE + vatRate, 2, RoundingMode.HALF_UP)
                    val targetNet = (groupGross - share).divide(BigDecimal.ONE + vatRate, 2, RoundingMode.HALF_UP)
                    val shareNetResidual = targetNet - itemNetSum

                    val effGross = if (isBillStorno) share else share.negate()
                    val effNet = if (isBillStorno) shareNetResidual.negate() else shareNetResidual

                    val (rBrutto, rNetto, rUst) = roundVatTriple(effGross, effNet, BigDecimal.ZERO)
                    result.add(
                        DsfinvkExportDto.BonposUstRowDto(
                            zKasseId = cashRegisterId,
                            zErstellung = zBon?.let { formatDateTime(it.createdAt) } ?: "",
                            zNr = zBon?.zbonNummer ?: 0L,
                            bonId = bonIdForBill(billId),
                            posZeile = plan.billWideRatePos(vatRate).toString(),
                            ustSchluessel = DsfinvkExportDto.VatKeyMapping.getVatKey(vatRate.toDouble()),
                            posBrutto = rBrutto.toDecimalString(),
                            posNetto = rNetto.toDecimalString(),
                            posUst = rUst.toDecimalString(),
                        ),
                    )
                }
            }
        }

        return result
    }

    /**
     * lines_vat rows for AV Vorgänge (orders, order-item cancellations, Kassenbuch lines) —
     * Tz. 3.1.1.1: „Für jede Position werden in dieser Datei die Informationen zu den
     * verwendeten USt-Sätzen festgehalten"; without them every AV Bonpos was an orphan in
     * the lines↔lines_vat join (audit BPOS-11). POS_ZEILE mirrors the AV producers' own
     * numbering (sequential 1..N / "1" / lineItem.lineNumber — no interleaved lines there).
     */

    /**
     * Public with `@TestOnlyApi` (not private) for the same reason as [aggregateKassenbuchBusinessCases]: the three
     * Kassenbuch VAT producers must be assertable INDEPENDENTLY. Round-5 C6 was invisible precisely
     * because they were only ever compared against each other.
     */
    internal fun generateAvLineVats(
        orders: List<DsfinvkOrder>,
        cancellations: List<DsfinvkCancellation>,
        kassenbuchEntries: List<DsfinvkKassenbuchEntry>,
        zBons: List<ZBonRecord>,
        cashRegisterId: String,
    ): List<DsfinvkExportDto.BonposUstRowDto> {
        val result = mutableListOf<DsfinvkExportDto.BonposUstRowDto>()

        fun row(
            zBon: ZBonRecord,
            bonId: String,
            posZeile: Int,
            rate: BigDecimal,
            gross: BigDecimal,
        ) {
            val key =
                if (rate.compareTo(BigDecimal.ZERO) == 0) {
                    DsfinvkExportDto.VatKeyMapping.NICHT_STEUERBAR
                } else {
                    DsfinvkExportDto.VatKeyMapping.getVatKey(rate.toDouble())
                }
            val net = gross.divide(BigDecimal.ONE + rate, 2, RoundingMode.HALF_UP)
            val (rBrutto, rNetto, rUst) = roundVatTriple(gross, net, gross - net)
            result.add(
                DsfinvkExportDto.BonposUstRowDto(
                    zKasseId = cashRegisterId,
                    zErstellung = formatDateTime(zBon.createdAt),
                    zNr = zBon.zbonNummer,
                    bonId = bonId,
                    posZeile = posZeile.toString(),
                    ustSchluessel = key,
                    posBrutto = rBrutto.toDecimalString(),
                    posNetto = rNetto.toDecimalString(),
                    posUst = rUst.toDecimalString(),
                ),
            )
        }

        orders.forEach { (order, items) ->
            val zBon = orderClosingFor(order, zBons) ?: return@forEach
            // POS_ZEILE follows the order's lines in id order, as generateOrderLineItems numbers them.
            items.forEachIndexed { index, item ->
                row(zBon, bonIdForOrder(order.id), index + 1, item.vatRate.toBigDecimal(), item.finalPrice.toBigDecimal())
            }
        }

        // M2: POS_ZEILE must match the batch numbering lines.csv uses for the same Vorgang.
        cancellations.groupBy(::cancellationBatchKey).forEach { (batchKey, batch) ->
            batch.sortedBy { it.cancellation.id }.forEachIndexed { index, (cancellation, item) ->
                val zBon = cancellationClosingFor(cancellation, zBons) ?: return@forEachIndexed
                row(zBon, bonIdForCancellationBatch(batchKey), index + 1, item.vatRate.toBigDecimal(), item.finalPrice.toBigDecimal().negate())
            }
        }

        kassenbuchEntries.forEach { entry ->
            val zBon =
                kassenbuchClosingFor(entry.header, zBons)
                    ?: return@forEach
            entry.lines.forEach { lineItem ->
                val amount = lineItem.vorzBetrag
                val lineGvTyp =
                    KassenbuchDsfinvkMapping.getGvTyp(
                        entry.header.entryType,
                        lineItem.kind,
                        amount,
                        entry.corrected?.entryType,
                    )
                // Round-7 C1/C2: PER-LINE classification through the SAME classifier the TSE
                // Kassenbeleg-V1 builder uses. The old entry-level `hasVatImplication` gate could
                // not express p. 118's entry, which legitimately mixes a container-5
                // MehrzweckgutscheinEinloesung line with 19 % and 7 % Umsatz lines — it was
                // patched by a hand-written MEHRZWECKGUTSCHEIN_EINLOESUNG special case here, now
                // redundant. It also booked CASH_WITHDRAWAL at key 5 although its GV_TYP is the
                // same `Auszahlung` as CASH_EXPENSE (p. 121 mandates the RATE container), so the
                // exporter emitted two identical Geschäftsvorfälle at two different USt keys.
                val rate =
                    KassenbuchTaxClassifier.effectiveVatRate(
                        lineGvTyp,
                        lineItem.ustSatz?.let { parseVatRate(it) },
                    )
                row(zBon, KassenbuchDsfinvkMapping.generateBonId(entry.header.id), lineItem.lineNumber, rate, amount)
            }
        }

        return result
    }

    /**
     * Parses VAT rate string to BigDecimal.
     *
     * Handles various formats: "19", "19,00", "0.19"
     */
    internal fun parseVatRate(vatRateStr: String): BigDecimal {
        val normalized = vatRateStr.replace(",", ".")
        val decimal = normalized.toBigDecimalOrNull() ?: return BigDecimal.ZERO

        // If value >= 1, it's a percentage (19 for 19%)
        // Convert to decimal (0.19)
        return if (decimal >= BigDecimal.ONE) {
            decimal.divide(BigDecimal(100), 4, RoundingMode.HALF_UP)
        } else {
            decimal
        }
    }

    // ============================================
    // HIGH PRIORITY: New Master Data Generation Methods
    // ============================================

    /**
     * Generates bonkopf_ust.csv row DTOs from bill VAT details.
     *
     * Per DSFinV-K spec 3.1.2.1: VAT breakdown per receipt header.
     */
    internal fun generateBonkopfUst(
        period: DsfinvkPeriod,
        bills: List<DsfinvkBill>,
        zBons: List<ZBonRecord>,
        cashRegisterId: String,
        kassenbuchEntries: List<DsfinvkKassenbuchEntry> = emptyList(),
    ): List<DsfinvkExportDto.BonkopfUstRowDto> {
        val zBonMap = zBons.associateBy { it.id }
        val result = mutableListOf<DsfinvkExportDto.BonkopfUstRowDto>()

        bills.forEach { row ->
            val bill = row.bill
            val zBon = zBonMap[bill.zbonId]
            val billId = bill.id

            // A storno reverse bill (deletedBill != null) carries NO BillVatDetail rows of its
            // own — the VAT breakdown lives on the original bill. Source from the original and
            // negate, mirroring sourceItemsOf()/generateLineVats(); otherwise this BON_ID's
            // transactions_vat.csv block would be empty while transactions.csv (UMS_BRUTTO) and
            // lines_vat.csv are correctly negated — a three-way per-BON_ID disagreement (H4).
            val isBillStorno = row.isStorno
            val sourceBill = if (isBillStorno) originalOf(period, bill) else bill
            val vatDetails = vatDetailsOf(period, sourceBill)

            vatDetails.forEach { vatDetail ->
                val vatRate = vatDetail.vatRate.toBigDecimal().toDouble()
                val totalAmount = vatDetail.totalAmount.toBigDecimal()
                val netAmount = vatDetail.netAmount.toBigDecimal()
                val vatAmount = vatDetail.vatAmount.toBigDecimal()
                val effectiveGross = if (isBillStorno) totalAmount.negate() else totalAmount
                val effectiveNet = if (isBillStorno) netAmount.negate() else netAmount
                val effectiveVat = if (isBillStorno) vatAmount.negate() else vatAmount
                val (rBrutto, rNetto, rUst) = roundVatTriple(effectiveGross, effectiveNet, effectiveVat)
                result.add(
                    DsfinvkExportDto.BonkopfUstRowDto(
                        zKasseId = cashRegisterId,
                        zErstellung = zBon?.let { formatDateTime(it.createdAt) } ?: "",
                        zNr = zBon?.zbonNummer ?: 0L,
                        bonId = bonIdForBill(billId),
                        ustSchluessel = DsfinvkExportDto.VatKeyMapping.getVatKey(vatRate),
                        bonBrutto = rBrutto.toDecimalString(),
                        bonNetto = rNetto.toDecimalString(),
                        bonUst = rUst.toDecimalString(),
                    ),
                )
            }

            // Mehrzweckgutschein redemption: negative key-5 decomposition row so that
            // Σ(transactions_vat) == UMS_BRUTTO after the tender netting (C1, example
            // V_2_3_02 Bsp. 2.2 — key 1 +50 / key 5 −50 for a fully voucher-paid 50-€ Bon).
            val voucherTender = voucherTenderTotal(row)
            if (voucherTender.signum() != 0) {
                result.add(
                    DsfinvkExportDto.BonkopfUstRowDto(
                        zKasseId = cashRegisterId,
                        zErstellung = zBon?.let { formatDateTime(it.createdAt) } ?: "",
                        zNr = zBon?.zbonNummer ?: 0L,
                        bonId = bonIdForBill(billId),
                        ustSchluessel = DsfinvkExportDto.VatKeyMapping.NICHT_STEUERBAR,
                        bonBrutto = voucherTender.negate().toDecimalString(),
                        bonNetto = voucherTender.negate().toDecimalString(),
                        bonUst = "0.00",
                    ),
                )
            }

            // TrinkgeldAN: non-taxable, no longer a BillVatDetail row (see plan 2026-09-16 P1).
            // lines_vat/businesscases already emit it at key 5; transactions_vat must agree or the
            // per-Beleg BRUTTO is short by the tip. NonTaxableTipCarrier returns ZERO for a
            // pre-upgrade bill, whose own 0 % row already produced a key-5 row in the loop above —
            // emitting another here would double-count it.
            //
            // A reverse bill carries no tip of its own, so the amount is read from the original and
            // negated, exactly as the VAT rows are. outsideVatDetails of the ORIGINAL is the SAME call
            // the signing site in BillServiceImpl.deleteBill ("6. Collect TSE signing data") negates,
            // so the signed WORM payload and this row read one formula.
            val carried =
                NonTaxableTipCarrier.outsideVatDetails(
                    tipRecipient = sourceBill.tipRecipient,
                    tips = sourceBill.tips.toBigDecimal(),
                    paidAmount = sourceBill.paidAmount.toBigDecimal(),
                    vatTotals = vatDetails.map { it.totalAmount.toBigDecimal() },
                )
            val employeeTip = if (isBillStorno) carried.negate() else carried
            if (employeeTip.signum() != 0) {
                result.add(
                    DsfinvkExportDto.BonkopfUstRowDto(
                        zKasseId = cashRegisterId,
                        zErstellung = zBon?.let { formatDateTime(it.createdAt) } ?: "",
                        zNr = zBon?.zbonNummer ?: 0L,
                        bonId = bonIdForBill(billId),
                        ustSchluessel = DsfinvkExportDto.VatKeyMapping.NICHT_STEUERBAR,
                        bonBrutto = employeeTip.toDecimalString(),
                        bonNetto = employeeTip.toDecimalString(),
                        bonUst = BigDecimal.ZERO.toDecimalString(),
                    ),
                )
            }

            // 4c Forderungsentstehung, Soll-Versteuerung (spec §5.4): the real key rows above keep
            // the VAT — it is owed at the sale — and the deferred gross is decomposed to key 5 so
            // Σ(transactions_vat) still equals the netted UMS_BRUTTO. Same shape as the voucher row
            // immediately above, which is the precedent this follows.
            val receivableTender = receivableTenderTotal(row)
            if (receivableTender.signum() != 0) {
                result.add(
                    DsfinvkExportDto.BonkopfUstRowDto(
                        zKasseId = cashRegisterId,
                        zErstellung = zBon?.let { formatDateTime(it.createdAt) } ?: "",
                        zNr = zBon?.zbonNummer ?: 0L,
                        bonId = bonIdForBill(billId),
                        ustSchluessel = DsfinvkExportDto.VatKeyMapping.NICHT_STEUERBAR,
                        bonBrutto = receivableTender.negate().toDecimalString(),
                        bonNetto = receivableTender.negate().toDecimalString(),
                        bonUst = "0.00",
                    ),
                )
            }

            // 4c-2c: a clearing has no bill_vat_detail to derive from, and an empty list yields NO
            // rows — which fails the compliance gate's Σ(transactions_vat) == UMS_BRUTTO per BON_ID.
            // Under Soll the VAT was booked at the Forderungsentstehung, so the whole amount sits at
            // key 5 with zero USt (worked example 1.6).
            clearingLineAmount(bill)?.let { clearedAmount ->
                result.add(
                    DsfinvkExportDto.BonkopfUstRowDto(
                        zKasseId = cashRegisterId,
                        zErstellung = zBon?.let { z -> formatDateTime(z.createdAt) } ?: "",
                        zNr = zBon?.zbonNummer ?: 0L,
                        bonId = bonIdForBill(billId),
                        ustSchluessel = DsfinvkExportDto.VatKeyMapping.NICHT_STEUERBAR,
                        bonBrutto = clearedAmount.toDecimalString(),
                        bonNetto = clearedAmount.toDecimalString(),
                        bonUst = "0.00",
                    ),
                )
            }
        }

        appendKassenbuchBonkopfUst(kassenbuchEntries, zBons, cashRegisterId, result)

        return collapseDuplicateVatKeys(result)
    }

    /**
     * Collapses rows that share one `Bonkopf_USt` key into a single summed row.
     *
     * DSFinV-K 3.1.2.1 makes (Z_KASSE_ID, Z_ERSTELLUNG, Z_NR, BON_ID, UST_SCHLUESSEL) the KEY of
     * `Bonkopf_USt`, so emitting that tuple twice is a MALFORMED export — and
     * [org.example.project.export.dsfinvk.builder.BonkopfUstCsvExporter] writes rows 1:1 with no
     * grouping, so both halves would ship.
     *
     * [generateBonkopfUst] appends into one list from FIVE independent sources — the `BillVatDetail`
     * loop, the Mehrzweckgutschein decomposition, the Forderungsentstehung block, the clearing block
     * and the employee-tip row — and FOUR of them emit key 5. The newly reachable collision is a
     * bill with a 0 %-rated ITEM (which maps to key 5) plus an employee tip: the loop emits the item
     * at key 5 and the tip block emits another. Voucher/receivable/clearing rows could already
     * collide with each other and with a 0 % item row, so this is pre-existing in kind.
     *
     * Nothing else could detect it: every invariant in the DSFinV-K suite is a SUM, and a split row
     * sums identically. `DsfinvkComplianceGateTest.assertTransactionsVatKeysAreUnique` is the
     * standing guard.
     *
     * Amounts are summed as [BigDecimal] and formatted ONCE at the end — never by adding formatted
     * strings. `toDecimalString()` is `setScale(2, HALF_UP).toString()`, so parsing back round-trips
     * exactly and a row with no duplicate re-emits byte-identically (it is returned untouched).
     * `groupBy` yields a LinkedHashMap, so groups keep first-appearance order and the export stays
     * byte-stable.
     *
     * Deliberately applied at the END of [generateBonkopfUst], not inside
     * [appendKassenbuchBonkopfUst] — that helper is called directly by producer-level tests with
     * their own sink, and collapsing inside it would silently change those fixtures. The only other
     * consumer of this list derives the set of (Z_NR, UST_SCHLUESSEL) pairs for `stamm_ust.csv`,
     * which is unaffected: collapsing merges duplicate tuples and never removes a distinct one.
     */
    private fun collapseDuplicateVatKeys(rows: List<DsfinvkExportDto.BonkopfUstRowDto>): List<DsfinvkExportDto.BonkopfUstRowDto> =
        rows
            .groupBy { listOf(it.zKasseId, it.zErstellung, it.zNr, it.bonId, it.ustSchluessel) }
            .map { (_, group) ->
                if (group.size == 1) {
                    group.single()
                } else {
                    group.first().copy(
                        bonBrutto = group.sumOf { BigDecimal(it.bonBrutto) }.toDecimalString(),
                        bonNetto = group.sumOf { BigDecimal(it.bonNetto) }.toDecimalString(),
                        bonUst = group.sumOf { BigDecimal(it.bonUst) }.toDecimalString(),
                    )
                }
            }

    /**
     * Rounds a brutto/netto/ust VAT triple to 2 decimals while preserving the identity
     * `brutto == netto + ust` exactly at the emitted scale (audit finding M1).
     *
     * Every VAT triple in this exporter is derived as `netto = gross / (1+rate)` (scale 4,
     * HALF_UP) and `ust = gross - netto` (so the identity holds exactly at full precision).
     * Rounding each of the three components independently to scale 2 can violate that identity
     * by 0.01 whenever netto/ust land on a `.xx5` tie (e.g. netto 8.405 + ust 1.595 = brutto
     * 10.000 -> netto rounds to 8.41, ust rounds to 1.60, sum 10.01 != brutto 10.00).
     *
     * BRUTTO is the reconciliation anchor across DSFinV-K CSVs — `transactions.UMS_BRUTTO`,
     * `Σ lines_vat.POS_BRUTTO` and `Σ transactions_vat.BON_BRUTTO` for a BON_ID must all agree,
     * and all three are computed from the same underlying gross amount independently of this
     * triple. So BRUTTO and NETTO are rounded directly (unchanged from their prior behavior,
     * preserving those cross-file invariants) and UST is derived as the residual
     * `brutto2 - netto2`, guaranteeing the identity holds by construction.
     */

    /**
     * A pending `lines_vat.csv` row (item / discount / item-specific-promo) awaiting the per-rate
     * group-residual correction ([applyLineVatGroupResidual]) before rounding+signing.
     * `gross`/`net` are in the NATURAL (non-storno) direction — the storno sign flip is applied
     * once, uniformly, at emission time, same as it always was per-row.
     */
    private data class PendingLineVatRow(
        val vatRate: BigDecimal,
        val ustSchluessel: Int,
        val gross: BigDecimal,
        var net: BigDecimal,
        /** lines.csv POS_ZEILE this VAT row belongs to — looked up from the BonposLinePlan (H11). */
        val posZeile: Int,
    )

    /**
     * Corrects the per-item/discount/item-specific-promo `POS_NETTO` rounding so each VAT-rate
     * group's rows sum to the SAME single-netted target `BillServiceImpl`/`BillVatDetail` uses
     * (`round(Σgross/(1+rate), 2)`) — mirroring the group-residual technique the BILL_WIDE
     * promotion path in [generateLineVats] already applies.
     *
     * Rounding each row's net INDEPENDENTLY (the prior behavior) drifts a cent whenever ≥2 rows
     * share a rate — e.g. two 2.60 items @19% independently round to 2.18 net each (Σ 4.36), but
     * the single-netted target is `round(5.20/1.19, 2) = 4.37` (RA-1 Finding 1). A promotion's own
     * Rabatt row happens to absorb this drift into itself (its residual is computed as
     * `target − actualSum`, so any internal inaccuracy of `actualSum` cancels out) — but a group
     * with NO promotion at all has no such row to catch it, hence the bug.
     *
     * The entire residual is placed on the LAST row of the group (in emission order), so each
     * row's own `gross` (brutto) is untouched ("Gross rows unchanged") and only that one row's
     * `net` — and therefore its derived `ust` via [roundVatTriple] (`ust = brutto − netto`) —
     * absorbs the correction.
     */
    private fun applyLineVatGroupResidual(rows: List<PendingLineVatRow>) {
        rows.groupBy { it.vatRate }.forEach { (rate, group) ->
            // Round-7 C6: sum the ROUNDED grosses — i.e. exactly the `POS_BRUTTO` values
            // [roundVatTriple] will emit — not the raw ones. The rows carry MIXED scales: an item
            // row's gross is the raw `chargedUnitPrice` (`unit_price` is `decimal(19,4)`, and a
            // sub-cent product price is reachable — nothing clamps `ProductDto.price` on write),
            // while its Rabatt row's gross comes from the scale-2 `discountRabattAmount` helper.
            // Netting the raw sum therefore targets a value that is neither `Σ POS_BRUTTO` nor
            // `BillVatDetail.totalAmount` (`transactions_vat`), and `Σ lines_vat` drifts a cent —
            // e.g. unitPrice 4.9010 @19 % with discount 0.85 (finalPrice 4.17) summed raw to
            // 4.1710 → target 3.51, against a `BON_NETTO` of 3.50 (round-5 BPOS-1 regression;
            // before it both operands were raw so the sum telescoped to `finalPrice` by accident).
            // Rounding first restores the telescoping and makes the target the same single netting
            // `BillServiceImpl.createBillVat` performs — Tz. 3.1.2 requires the Bonkopf's VAT split
            // to be derivable from the positions.
            val grossSum = group.fold(BigDecimal.ZERO) { acc, r -> acc + r.gross.setScale(2, RoundingMode.HALF_UP) }
            val target = BillVatNetting.singleNet(grossSum, rate)
            val naiveSum = group.fold(BigDecimal.ZERO) { acc, r -> acc + r.net }
            val residual = target - naiveSum
            if (residual.compareTo(BigDecimal.ZERO) != 0) {
                val last = group.last()
                last.net = last.net + residual
            }
        }
    }

    /** One VAT-rate slice of an apportioned OWNER tip. */
    internal data class OwnerTipShare(
        val vatRate: BigDecimal,
        val ustSchluessel: Int,
        val gross: BigDecimal,
        val net: BigDecimal,
        val vat: BigDecimal,
    )

    /**
     * Apportions a taxable OWNER tip (TrinkgeldAG) across the bill's item VAT rates using the SAME
     * penny-exact largest-remainder split (`PromotionApportionment.apportion`) `BillServiceImpl`
     * uses to fold the tip into `BillVatDetail` — but weighted by the POST-promotion per-rate
     * totals, NOT the raw `finalPrice` sums (Round-3 INV-F2). `BillServiceImpl.createBill` feeds
     * the tip apportionment its `vatToTotalPrice` map, which has ALREADY had item-specific promo
     * deductions subtracted from each rate AND bill-wide deductions distributed across rates. Raw
     * `finalPrice` weights matched only when no promotion existed; the moment a promo shared a
     * multi-rate bill the export's per-rate tip share diverged from the signed `BillVatDetail`
     * (and so `transactions_vat`) by up to a cent per key. Reproducing the post-promotion weights
     * here — via the same helper math [billWidePromotionShares] uses — makes the gross shares
     * IDENTICAL to the service's by construction (determinism guaranteed by
     * [PromotionApportionment]'s tie-breaking).
     *
     * The NET share is derived via the same group-residual technique the bill-wide promotion path
     * uses: the combined (item-gross + tip-share) total for the rate is netted ONCE — exactly
     * mirroring `BillServiceImpl.createBillVat`'s single `totalAmount.divide(vatRate, 2)` — and the
     * tip's own net is the RESIDUAL against the item rows' already-netted total, rather than an
     * independently-rounded value. This keeps `lines_vat` reconciled with `transactions_vat` per
     * (BON_ID, UST_SCHLUESSEL) even when the bill spans multiple VAT rates.
     *
     * The weights come from `OwnerTipWeights` via [OwnerTipApportionment], as for `BillServiceImpl`: the
     * post-promotion per-rate gross, then the charged item gross when a promotion discounted the
     * bill to zero, then the item count. An owner tip is taxable at the rate of the underlying
     * supply (Anhang I p. 120), and a zero price does not change that rate — so the tip is written
     * to key 5 ("Nicht steuerbar") only for a bill with no items at all, where there is no supply
     * whose rate it could follow.
     *
     * [tipAmount] is passed ALREADY SIGNED (negative on a storno reverse bill), so the shares
     * carry the correct sign and a full reversal nets to zero. [orderItems] are the ORIGINAL
     * (positive) item rows for the bill (see `sourceItemsOf`); [billPromotions] are the bill's
     * promotion rows (resolved on the SAME sourceBillId as `orderItems`, so a storno reverses
     * identically).
     */
    internal fun apportionOwnerTip(
        orderItems: List<OrderItemRecord>,
        tipAmount: BigDecimal,
        billPromotions: List<BillPromotionRecord>,
    ): List<OwnerTipShare> {
        // Post-promotion per-rate weights == BillServiceImpl.createBill's vatToTotalPrice (summed
        // per rate). Derived from the SAME [billWidePromotionShares] helper the bill-wide Rabatt
        // lines use — a single source of truth for the promotion-weighting rule (INV-F2), so a
        // future change to that rule lands in one place and the tip split can't silently drift
        // from the Rabatt split (and thus from BillVatDetail) again. The helper's `weightsByRate`
        // is Σ finalPrice per rate MINUS item-specific deductions; `billWideShareByRate` is that
        // rate's share of the aggregated bill-wide deduction (all-zero when there is none). Their
        // difference is exactly the per-rate total BillServiceImpl folds the tip into.
        val (weightsByRate, billWideShareByRate) = billWidePromotionShares(orderItems, billPromotions)
        val grossByRate =
            weightsByRate.mapValues { (rate, weight) ->
                weight - (billWideShareByRate[rate] ?: BigDecimal.ZERO)
            }

        val itemsByRate = orderItems.groupBy { it.vatRate.toBigDecimal() }
        // Apportion + group-residual net on the MAGNITUDE of the tip, then re-apply the sign, so a
        // storno reverse bill (tipAmount negative) produces the EXACT negation of the original
        // share/net/vat (A3-2). `grossByRate` is the POST-promotion per-rate gross (magnitude-
        // positive for a real sale), so netting `(groupGross ± share)` on a signed share was NOT
        // sign-symmetric — the reverse
        // Beleg's tip net drifted a cent from the negated transactions_vat anchor (which is the
        // original BillVatDetail negated). Computing on `absTip` and negating keeps
        // Σlines_vat.POS_UST == Σtransactions_vat.BON_UST per (BON_ID, UST_SCHLUESSEL) on both.
        //
        // The split itself is THE shared OwnerTipApportionment — the one BillServiceImpl signs and
        // BillToInvoiceMapper takes back out of the Ausgangsrechnung — keyed here per rate.
        val sign = tipAmount.signum()
        val absTip = tipAmount.abs()
        val shareByRate =
            OwnerTipApportionment.split(
                tip = absTip,
                basis =
                    OwnerTipBasis(
                        postPromotionGross = grossByRate,
                        chargedGross = itemsByRate.mapValues { (_, items) -> items.sumOf { it.finalPrice.toBigDecimal() } },
                        itemCount = itemsByRate.mapValues { (_, items) -> BigDecimal(items.size) },
                        rateOf = { it },
                    ),
                tieBreaker = Comparator.naturalOrder(),
            )
        if (shareByRate == null) {
            // No items at all (mirrors BillServiceImpl): there is no supply whose rate the tip could
            // follow, so it becomes ONE 0%/key-5 "Nicht steuerbar" row. tipAmount is already
            // signed, so a storno reversal negates this row symmetrically.
            return listOf(
                OwnerTipShare(
                    vatRate = BigDecimal.ZERO,
                    ustSchluessel = DsfinvkExportDto.VatKeyMapping.getVatKey(0.0),
                    gross = tipAmount,
                    net = tipAmount,
                    vat = BigDecimal.ZERO,
                ),
            )
        }

        return shareByRate.toSortedMap().mapNotNull { (vatRate, _) ->
            val groupGross = grossByRate[vatRate] ?: BigDecimal.ZERO
            val absShare = shareByRate[vatRate] ?: BigDecimal.ZERO
            if (absShare.compareTo(BigDecimal.ZERO) == 0) return@mapNotNull null
            // Group-residual netting (mirrors the BILL_WIDE promotion Rabatt row): net the
            // COMBINED (item + tip) total once, then take the tip's net as the residual against
            // the items' own already-netted total, so item_net + tip_net == round((groupGross +
            // share)/rate, 2) == BillVatDetail's single-fold netAmount for this rate.
            val itemNet = groupGross.divide(BigDecimal.ONE + vatRate, 2, RoundingMode.HALF_UP)
            val combinedNet = (groupGross + absShare).divide(BigDecimal.ONE + vatRate, 2, RoundingMode.HALF_UP)
            val absNet = combinedNet - itemNet
            val signFactor = BigDecimal(sign)
            OwnerTipShare(
                vatRate = vatRate,
                ustSchluessel = DsfinvkExportDto.VatKeyMapping.getVatKey(vatRate.toDouble()),
                gross = absShare * signFactor,
                net = absNet * signFactor,
                vat = (absShare - absNet) * signFactor,
            )
        }
    }

    internal fun roundVatTriple(
        brutto: BigDecimal,
        netto: BigDecimal,
        @Suppress("UNUSED_PARAMETER") ust: BigDecimal,
    ): Triple<BigDecimal, BigDecimal, BigDecimal> {
        val brutto2 = brutto.setScale(2, RoundingMode.HALF_UP)
        val netto2 = netto.setScale(2, RoundingMode.HALF_UP)
        val ust2 = brutto2 - netto2
        return Triple(brutto2, netto2, ust2)
    }
}
