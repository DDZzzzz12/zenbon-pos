package org.example.project.features.dsfinvk.data.service

import org.example.project.core.domain.dto.dsfinvk.DsfinvkExportDto
import org.example.project.core.domain.enums.bill.TipRecipient
import org.example.project.core.domain.enums.product.ProductType
import org.example.project.core.utils.DsfinvkFieldLimits
import org.example.project.features.bill.domain.models.BillPromotionRecord
import org.example.project.features.bill.domain.models.BillRecord
import org.example.project.features.dsfinvk.data.service.DsfinvkBonIds.bonIdForBill
import org.example.project.features.dsfinvk.data.service.DsfinvkBonIds.bonIdForCancellationBatch
import org.example.project.features.dsfinvk.data.service.DsfinvkBonIds.bonIdForOrder
import org.example.project.features.dsfinvk.data.service.DsfinvkBonIds.cancellationBatchKey
import org.example.project.features.dsfinvk.data.service.DsfinvkFormatting.formatDateTime
import org.example.project.features.dsfinvk.data.service.DsfinvkPaymentRows.clearingLineAmount
import org.example.project.features.dsfinvk.data.service.DsfinvkPaymentRows.receivableTenderTotal
import org.example.project.features.dsfinvk.data.service.DsfinvkPaymentRows.redemptionsForBeleg
import org.example.project.features.dsfinvk.data.service.DsfinvkPeriodLookups.cancellationClosingFor
import org.example.project.features.dsfinvk.data.service.DsfinvkPeriodLookups.orderClosingFor
import org.example.project.features.dsfinvk.data.service.DsfinvkPeriodLookups.productOf
import org.example.project.features.dsfinvk.data.service.DsfinvkVatRows.roundVatTriple
import org.example.project.features.order.domain.models.OrderItemRecord
import org.example.project.features.product.domain.models.ProductRecord
import org.example.project.features.zBon.domain.models.ZBonRecord
import org.example.project.utils.PromotionApportionment
import org.example.project.utils.formatter.toDecimalString
import org.example.project.utils.toBigDecimal
import java.math.BigDecimal
import java.math.RoundingMode

/**
 * The DSFinV-K `lines.csv` (Bonpos) rows, their sub items and item amounts, and the GV/BON type and promotion helpers.
 *
 * Split out of [DsfinvkExportServiceImpl]; the members are moved verbatim.
 */
internal object DsfinvkLineItemRows {
    // ============================================
    // Private helper methods for data transformation
    // ============================================

    /**
     * m11: the ARTIKELTEXT of a percentage Rabatt line.
     *
     * This was `((1 - factor) * 100).toInt()`, which TRUNCATES: a 7,5 % discount printed
     * „Rabatt 7%" while the Beleg handed to the customer said 7,5 %. The *amount* in STK_BR was
     * always right, so nothing reconciled wrong — but ARTIKELTEXT is what a Prüfer reads beside
     * the printed receipt, and the two disagreed on a fiscal document.
     *
     * Rendered with the minimum decimals that stay truthful (7 → „7%", 7,5 → „7,5%") and a German
     * decimal comma, matching the printed Beleg rather than the CSV's own numeric convention —
     * ARTIKELTEXT is free text (Alpha), not a Numeric column, so `formatDecimal` never touches it.
     */
    internal fun rabattLabel(discountFactor: BigDecimal): String {
        val percent =
            (BigDecimal.ONE - discountFactor)
                .multiply(BigDecimal(100))
                .setScale(2, RoundingMode.HALF_UP)
                .stripTrailingZeros()
        return "Rabatt ${percent.toPlainString().replace('.', ',')}%"
    }

    /**
     * Generates lines.csv row DTOs from order items using BonposRowDto.
     *
     * Determines the correct GV_TYP (business case type) for each line item based on:
     * - Product type (regular sale, voucher purchase)
     * - Discount application (generates separate Rabatt line)
     * - Bill status (cancelled = Storno)
     * - Voucher redemptions (MehrzweckgutscheinEinloesung)
     */
    internal fun generateLineItems(
        period: DsfinvkPeriod,
        bills: List<DsfinvkBill>,
        zBons: List<ZBonRecord>,
        cashRegisterId: String,
        /** When provided, records every POS_ZEILE assignment — the single numbering authority all child files consume (H11). */
        plans: MutableMap<Long, org.example.project.export.dsfinvk.builder.BonposLinePlan>? = null,
        /** BON_ID → the Bon's attributed transactions.csv TERMINAL_ID; the POS_TERMINAL_ID of its GV lines (Anhang E p. 93). */
        bonTerminalIds: Map<String, String> = emptyMap(),
        /** The till each item was entered on — the POS_TERMINAL_ID of its item and item-discount lines. */
        orderLineTerminals: OrderLineTerminals = OrderLineTerminals.of(period),
    ): List<DsfinvkExportDto.BonposRowDto> {
        val zBonMap = zBons.associateBy { it.id }
        val result = mutableListOf<DsfinvkExportDto.BonposRowDto>()

        bills.forEach { tendered ->
            val bill = tendered.bill
            val zBon = zBonMap[bill.zbonId]
            val billId = bill.id
            // DSFinV-K Tz. 3.1.1.1: P_STORNO must NOT be used once TSE-signed.
            // Storno is represented by BON_STORNO="1" at header level + negative amounts.
            val isBillStorno = tendered.isStorno
            // POS_TERMINAL_ID of every GV line applied at settlement (promotion Rabatt, Gutschein,
            // Forderung, Trinkgeld): the terminal the Bon was settled on — exactly its attributed
            // TERMINAL_ID, empty when that is. Item lines and their item-discount Rabatt line name
            // the terminal the item was entered on instead.
            val settledOn = bonTerminalIds[bonIdForBill(billId)]

            // For storno: use original bill's items (items stay linked to original bill)
            val orderItems = sourceItemsOf(period, bill)

            val plan =
                org.example.project.export.dsfinvk.builder
                    .BonposLinePlan()
            plans?.put(billId, plan)
            var lineNumber = 1

            orderItems.forEach { item ->
                // Determine GV_TYP from the product (a Storno is BON_STORNO and negative amounts, not a GV_TYP)
                val product = productOf(period, item)
                val gvTyp = determineGvTyp(product)
                val gvName = determineGvName(gvTyp)

                // Pre-discount CHARGED base = unitPrice + priced extras — matches
                // OrderServiceImpl: finalPrice = (unitPrice + extrasDelta) * discount. Using
                // the bare unitPrice dropped the extras from Bonpos on discounted items and
                // could suppress the Rabatt line entirely (audit H13b).
                val originalPrice = chargedUnitPrice(period, item)
                val discountFactor = item.discount.toBigDecimal()
                val hasDiscount = discountFactor < BigDecimal.ONE

                // Tz. 4.2.5: on reversals „Lediglich das Vorzeichen für das Feld MENGE ändert
                // sich" — MENGE carries the sign, STK_BR stays the (Grund)Preis (BPOS-5).
                // A deposit-return line carries a negative value by data contract; a storno
                // of such a line flips it back positive: sign = (value<0) XOR isBillStorno.
                val price = if (hasDiscount) originalPrice else item.finalPrice.toBigDecimal()
                val negativeLine = (price.signum() < 0) != isBillStorno
                val stkBrMagnitude = price.abs()

                // Add main line item (at original or final price depending on discount)
                result.add(
                    DsfinvkExportDto.BonposRowDto(
                        zKasseId = cashRegisterId,
                        zErstellung = zBon?.let { formatDateTime(it.createdAt) } ?: "",
                        zNr = zBon?.zbonNummer ?: 0L,
                        bonId = bonIdForBill(billId),
                        posZeile = lineNumber.toString(),
                        // Voucher SALE lines carry the voucher number too — the official
                        // example V_2_3_02 fills GUTSCHEIN_NR on the Kauf position so the
                        // lifecycle Kauf→Einlösung is traceable (audit BPOS-14).
                        gutscheinNr =
                            if (product.productType == ProductType.VOUCHER) {
                                period.vouchersByItem[item.id]?.voucherNumber
                            } else {
                                null
                            },
                        artikeltext = product.name,
                        posTerminalId = orderLineTerminals.of(item, orderlessFallback = settledOn),
                        gvTyp = gvTyp,
                        gvName = gvName,
                        inhaus = if (!item.takeAway) "1" else "0",
                        pStorno = "0", // DSFinV-K Tz. 3.1.1.1: forbidden after TSE signing
                        agenturId = null,
                        artNr = product.id.toString(),
                        gtin = null,
                        warengrId = product.categoryId.toString(),
                        warengr = product.categoryName,
                        menge = if (negativeLine) "-1.000" else "1.000",
                        faktor = "1.000",
                        einheit = "Stk",
                        stkBr = stkBrMagnitude.toDecimalString(),
                    ),
                )
                plan.recordItem(item.id, lineNumber)
                lineNumber++

                // If a Rabatt row is due, add it. The decision AND the magnitude come from the
                // ONE shared predicate (round-4 BPOS-1) that lines_vat and businesscases also
                // use — lines.csv is the POS_ZEILE authority, so a child producer must never
                // reach a different verdict. See discountRabattAmount for the INV-F7 contract.
                val discountAmount = discountRabattAmount(period, item)
                if (discountAmount != null) {
                    plan.recordDiscount(item.id, lineNumber)
                    // Normal: negative discount; Storno: positive (reversing the discount)
                    val effectiveDiscount = if (isBillStorno) discountAmount else discountAmount.negate()
                    result.add(
                        DsfinvkExportDto.BonposRowDto(
                            zKasseId = cashRegisterId,
                            zErstellung = zBon?.let { formatDateTime(it.createdAt) } ?: "",
                            zNr = zBon?.zbonNummer ?: 0L,
                            bonId = bonIdForBill(billId),
                            posZeile = lineNumber.toString(),
                            gutscheinNr = null,
                            artikeltext = rabattLabel(discountFactor),
                            // An item discount is entered with the item at order creation, so its Rabatt line
                            // names the item's terminal, like the item line it belongs to (Anhang E p. 93).
                            posTerminalId = orderLineTerminals.of(item, orderlessFallback = settledOn),
                            gvTyp = DsfinvkExportDto.BusinessCaseTypes.RABATT,
                            gvName = "Rabatt",
                            inhaus = if (!item.takeAway) "1" else "0",
                            pStorno = "0",
                            agenturId = null,
                            artNr = null,
                            gtin = null,
                            warengrId = null,
                            warengr = null,
                            menge = "1.000",
                            faktor = "1.000",
                            einheit = "Stk",
                            stkBr = effectiveDiscount.toDecimalString(),
                        ),
                    )
                    lineNumber++
                }
            }

            // Add voucher redemption lines for this bill (queried through payments)
            val voucherRedemptions = redemptionsForBeleg(period, bill)
            voucherRedemptions.forEach { redemption ->
                // Normal: negative (redemption offsets revenue); Storno: positive (reversing
                // the redemption on the original bill's row, which the reverse bill re-reads
                // through the original) — mirrors the discount-line sign flip at effectiveDiscount.
                val redeemAmount = redemption.redeemAmount.toBigDecimal()
                val effectiveRedeemAmount = if (isBillStorno) redeemAmount else redeemAmount.negate()
                result.add(
                    DsfinvkExportDto.BonposRowDto(
                        zKasseId = cashRegisterId,
                        zErstellung = zBon?.let { formatDateTime(it.createdAt) } ?: "",
                        zNr = zBon?.zbonNummer ?: 0L,
                        bonId = bonIdForBill(billId),
                        posZeile = lineNumber.toString(),
                        gutscheinNr = redemption.voucherNumber,
                        artikeltext = "Gutschein ${redemption.voucherNumber}",
                        posTerminalId = settledOn,
                        gvTyp = DsfinvkExportDto.BusinessCaseTypes.MEHRZWECKGUTSCHEIN_EINLOESUNG,
                        gvName = "Gutscheineinlösung",
                        // Round-3 BPOS-4: a voucher redemption is a tender/GV line, not an
                        // Inhaus/Außerhaus goods sale — Anhang G allows ''; render empty.
                        inhaus = "",
                        pStorno = "0", // DSFinV-K Tz. 3.1.1.1: forbidden after TSE signing
                        agenturId = null,
                        artNr = null,
                        gtin = null,
                        warengrId = null,
                        warengr = null,
                        menge = "1.000",
                        faktor = "1.000",
                        einheit = "Stk",
                        stkBr = effectiveRedeemAmount.toDecimalString(),
                    ),
                )
                plan.recordVoucher(redemption.id, lineNumber)
                lineNumber++
            }

            // 4c Forderungsentstehung (spec §5.4): the deferred gross gets its own balancing line,
            // negative, at key 5 — the lines.csv twin of the transactions_vat key-5 row, so
            // Σ(lines) equals the netted UMS_BRUTTO exactly as it does for a voucher redemption.
            // The Umsatz lines above are untouched: the goods were sold, only the money is owed.
            val receivableLineTotal = receivableTenderTotal(tendered)
            if (receivableLineTotal.signum() != 0) {
                result.add(
                    DsfinvkExportDto.BonposRowDto(
                        zKasseId = cashRegisterId,
                        zErstellung = zBon?.let { formatDateTime(it.createdAt) } ?: "",
                        zNr = zBon?.zbonNummer ?: 0L,
                        bonId = bonIdForBill(billId),
                        posZeile = lineNumber.toString(),
                        gutscheinNr = null,
                        artikeltext = "Forderung",
                        posTerminalId = settledOn,
                        gvTyp = DsfinvkExportDto.BusinessCaseTypes.FORDERUNGSENTSTEHUNG,
                        gvName = "Forderungsentstehung",
                        inhaus = "", // a GV line, not a goods sale — Anhang G allows empty
                        pStorno = "0", // DSFinV-K Tz. 3.1.1.1: forbidden after TSE signing
                        agenturId = null,
                        artNr = null,
                        gtin = null,
                        warengrId = null,
                        warengr = null,
                        menge = "1.000",
                        faktor = "1.000",
                        einheit = "Stk",
                        stkBr = receivableLineTotal.negate().toDecimalString(),
                    ),
                )
                plan.recordReceivable(lineNumber)
                lineNumber++
            }

            // 4c-2c Forderungsauflösung: a clearing carries no goods, so the whole tendered amount
            // is ONE positive GV line at key 5 — the lines.csv twin of the key-5 transactions_vat
            // row above, so Σ(lines) == UMS_BRUTTO. No Umsatz line exists: nothing was sold here.
            clearingLineAmount(bill)?.let { clearedAmount ->
                result.add(
                    DsfinvkExportDto.BonposRowDto(
                        zKasseId = cashRegisterId,
                        zErstellung = zBon?.let { z -> formatDateTime(z.createdAt) } ?: "",
                        zNr = zBon?.zbonNummer ?: 0L,
                        bonId = bonIdForBill(billId),
                        posZeile = lineNumber.toString(),
                        gutscheinNr = null,
                        artikeltext = "Forderungsausgleich",
                        posTerminalId = settledOn,
                        gvTyp = DsfinvkExportDto.BusinessCaseTypes.FORDERUNGSAUFLOESUNG,
                        gvName = "Forderungsauflösung",
                        inhaus = "", // a GV line, not a goods sale — Anhang G allows empty
                        pStorno = "0", // DSFinV-K Tz. 3.1.1.1: forbidden after TSE signing
                        agenturId = null,
                        artNr = null,
                        gtin = null,
                        warengrId = null,
                        warengr = null,
                        menge = "1.000",
                        faktor = "1.000",
                        einheit = "Stk",
                        stkBr = clearedAmount.toDecimalString(),
                    ),
                )
                plan.recordClearing(lineNumber)
                lineNumber++
            }

            // Add tip line if tips were given on this bill
            // For storno: tips is already negated on the reverse bill
            val tipAmount = bill.tips.toBigDecimal()
            if (tipAmount.compareTo(BigDecimal.ZERO) != 0) {
                // Determine tip GV_TYP based on recipient (AN = Arbeitnehmer/Employee, AG = Arbeitgeber/Employer)
                val tipGvTyp =
                    when (bill.tipRecipient) {
                        TipRecipient.EMPLOYEE -> DsfinvkExportDto.BusinessCaseTypes.TRINKGELD_AN
                        TipRecipient.OWNER -> DsfinvkExportDto.BusinessCaseTypes.TRINKGELD_AG
                    }
                val tipGvName =
                    when (bill.tipRecipient) {
                        TipRecipient.EMPLOYEE -> "Trinkgeld (Arbeitnehmer)"
                        TipRecipient.OWNER -> "Trinkgeld (Arbeitgeber)"
                    }

                result.add(
                    DsfinvkExportDto.BonposRowDto(
                        zKasseId = cashRegisterId,
                        zErstellung = zBon?.let { formatDateTime(it.createdAt) } ?: "",
                        zNr = zBon?.zbonNummer ?: 0L,
                        bonId = bonIdForBill(billId),
                        posZeile = lineNumber.toString(),
                        gutscheinNr = null,
                        artikeltext = tipGvName,
                        posTerminalId = settledOn,
                        gvTyp = tipGvTyp,
                        gvName = tipGvName,
                        // Round-3 BPOS-4: a tip is not an Inhaus/Außerhaus goods sale — render empty.
                        inhaus = "",
                        pStorno = "0",
                        agenturId = null,
                        artNr = null,
                        gtin = null,
                        warengrId = null,
                        warengr = null,
                        menge = "1.000",
                        faktor = "1.000",
                        einheit = "Stk",
                        stkBr = tipAmount.toDecimalString(),
                    ),
                )
                plan.recordTip(lineNumber)
                lineNumber++
            }

            // Add promotion Rabatt lines for promotional voucher deductions
            // Round-3 KABS-2b (Bonpos-level twin): resolve promos on the ORIGINAL bill for a storno
            // (reverse bills carry no BillPromotion rows), as sourcePromotionsOf does —
            // the effectiveAmount sign-flip below then reverses the original's Rabatt line so
            // Σ lines(MENGE×STK_BR) nets to the reverse bill's UMS_BRUTTO.
            val billPromotions = sourcePromotionsOf(period, bill)

            billPromotions.forEach { billPromotion ->
                if (billPromotion.orderItemId != null) {
                    // ITEM_SPECIFIC promotion: single Rabatt line
                    val promotionName = billPromotion.promotionName
                    val target = promotionTargetOf(period, billPromotion)
                    val deducted = billPromotion.deductedAmount.toBigDecimal()
                    val effectiveAmount = if (isBillStorno) deducted else deducted.negate()
                    result.add(
                        DsfinvkExportDto.BonposRowDto(
                            zKasseId = cashRegisterId,
                            zErstellung = zBon?.let { formatDateTime(it.createdAt) } ?: "",
                            zNr = zBon?.zbonNummer ?: 0L,
                            bonId = bonIdForBill(billId),
                            posZeile = lineNumber.toString(),
                            gutscheinNr = null,
                            artikeltext = "Aktion: $promotionName",
                            posTerminalId = settledOn,
                            gvTyp = DsfinvkExportDto.BusinessCaseTypes.RABATT,
                            gvName = "Rabatt",
                            inhaus = if (!target.takeAway) "1" else "0",
                            pStorno = "0",
                            agenturId = null,
                            artNr = null,
                            gtin = null,
                            warengrId = null,
                            warengr = null,
                            menge = "1.000",
                            faktor = "1.000",
                            einheit = "Stk",
                            stkBr = effectiveAmount.toDecimalString(),
                        ),
                    )
                    plan.recordItemPromo(billPromotion.id, lineNumber)
                    lineNumber++
                }
            }

            // BILL_WIDE promotions: ONE aggregated Rabatt line per VAT rate, using the SAME
            // A3-3/A3-4 weights+largest-remainder split lines_vat and BillVatDetail use — the
            // old per-promo pro-rata rows disagreed with lines_vat in both COUNT and amount
            // whenever two bill-wide promos (or an item-specific promo) shared the bill (H11).
            val billWidePromosForLines = billPromotions.filter { it.orderItemId == null }
            if (billWidePromosForLines.isNotEmpty()) {
                // M1: `PromotionTable.name` is varchar(200), so two bill-wide promotions reach 410
                // characters against ARTIKELTEXT's declared 255 — the overflow exists only in
                // COMBINATION, so unlike BEDIENER_NAME/KUNDE_NAME/WARENGR/ZAHLART_NAME there is no
                // write moment at which it can be rejected. Clamping a GENERATED label is not the
                // silent rewriting of a fiscal record that C7 forbids: STK_BR (the auditable
                // amount) is untouched and every promotion stays fully recorded in its own rows.
                // The ellipsis keeps the abbreviation visible.
                //
                // The structurally cleaner fix — one Bonpos line per promotion — is deliberately
                // NOT done here: it would reopen H11, because apportioning each promotion
                // separately does not compose with the single combined apportionment that
                // lines_vat and BillVatDetail are built from. Tracked as its own task.
                val promoNames = billWidePromosForLines.joinToString(", ") { it.promotionName }
                val promoArtikeltext =
                    DsfinvkFieldLimits.clampGeneratedLabel(
                        "Aktion: $promoNames",
                        DsfinvkFieldLimits.ARTIKELTEXT,
                    )
                val (_, shareByRate) = billWidePromotionShares(orderItems, billPromotions)
                shareByRate.forEach { (vatRate, share) ->
                    if (share.compareTo(BigDecimal.ZERO) == 0) return@forEach
                    val effectiveAmount = if (isBillStorno) share else share.negate()
                    result.add(
                        DsfinvkExportDto.BonposRowDto(
                            zKasseId = cashRegisterId,
                            zErstellung = zBon?.let { formatDateTime(it.createdAt) } ?: "",
                            zNr = zBon?.zbonNummer ?: 0L,
                            bonId = bonIdForBill(billId),
                            posZeile = lineNumber.toString(),
                            gutscheinNr = null,
                            artikeltext = promoArtikeltext,
                            posTerminalId = settledOn,
                            gvTyp = DsfinvkExportDto.BusinessCaseTypes.RABATT,
                            gvName = "Rabatt",
                            // Round-3 BPOS-4: a bill-wide promotion is not tied to a single
                            // Inhaus/Außerhaus goods line — render empty.
                            inhaus = "",
                            pStorno = "0",
                            agenturId = null,
                            artNr = null,
                            gtin = null,
                            warengrId = null,
                            warengr = null,
                            menge = "1.000",
                            faktor = "1.000",
                            einheit = "Stk",
                            stkBr = effectiveAmount.toDecimalString(),
                        ),
                    )
                    plan.recordBillWideRate(vatRate, lineNumber)
                    lineNumber++
                }
            }
        }

        return result
    }

    /**
     * Determines the BON_TYP (receipt type) for a bill.
     *
     * Per DSFinV-K Anhang B:
     * - AVTraining: Training mode receipts (not fiscally relevant)
     * - AVBelegstorno: Storno/cancellation of previous transaction
     * - Beleg: Standard receipt with payment
     *
     * @param bill The bill to classify
     * @param isStorno Whether this bill is a storno (cancellation)
     * @return The appropriate DSFinV-K BON_TYP value
     */
    internal fun determineBonTyp(
        bill: BillRecord,
        isStorno: Boolean,
    ): String =
        when {
            // Training mode takes precedence - not fiscally relevant
            bill.isTraining -> DsfinvkExportDto.ReceiptTypes.AV_TRAINING
            // Storno: DSFinV-K Tz. 4.2.1/4.2.2 — AVBelegstorno cannot be used with TSE.
            // TSE-secured storno must use BON_TYP="Beleg" with BON_STORNO="1" and inverted amounts.
            isStorno -> DsfinvkExportDto.ReceiptTypes.BELEG
            // Standard receipt
            else -> DsfinvkExportDto.ReceiptTypes.BELEG
        }

    /**
     * The GV_TYP (business case type) of a line selling [product]. A Storno is not a GV_TYP of its own: it is carried by
     * the BON_STORNO flag and negative amounts.
     */
    internal fun determineGvTyp(product: ProductRecord): String = determineGvTyp(product.isDeposit, product.isDepositReturn, product.productType)

    internal fun determineGvTyp(
        isDeposit: Boolean,
        isDepositReturn: Boolean,
        productType: ProductType,
    ): String {
        // Check for deposit (Pfand) products first
        if (isDeposit) {
            return DsfinvkExportDto.BusinessCaseTypes.PFAND
        }

        if (isDepositReturn) {
            return DsfinvkExportDto.BusinessCaseTypes.PFAND_RUECKZAHLUNG
        }

        // Check product type for voucher sales
        return when (productType) {
            ProductType.VOUCHER -> DsfinvkExportDto.BusinessCaseTypes.MEHRZWECKGUTSCHEIN_KAUF
            else -> DsfinvkExportDto.BusinessCaseTypes.UMSATZ
        }
    }

    /**
     * Gets the German display name for a GV_TYP.
     *
     * @param gvTyp The business case type code
     * @return Human-readable German name
     */
    internal fun determineGvName(gvTyp: String): String =
        when (gvTyp) {
            DsfinvkExportDto.BusinessCaseTypes.UMSATZ -> "Verkauf"
            DsfinvkExportDto.BusinessCaseTypes.RABATT -> "Rabatt"
            DsfinvkExportDto.BusinessCaseTypes.AUFSCHLAG -> "Aufschlag"
            DsfinvkExportDto.BusinessCaseTypes.MEHRZWECKGUTSCHEIN_KAUF -> "Gutscheinkauf"
            DsfinvkExportDto.BusinessCaseTypes.MEHRZWECKGUTSCHEIN_EINLOESUNG -> "Gutscheineinlösung"
            DsfinvkExportDto.BusinessCaseTypes.EINZWECKGUTSCHEIN_KAUF -> "Einzweckgutscheinkauf"
            DsfinvkExportDto.BusinessCaseTypes.EINZWECKGUTSCHEIN_EINLOESUNG -> "Einzweckgutscheineinlösung"
            DsfinvkExportDto.BusinessCaseTypes.TRINKGELD_AN -> DsfinvkExportDto.BusinessCaseNames.TRINKGELD_AN
            DsfinvkExportDto.BusinessCaseTypes.TRINKGELD_AG -> DsfinvkExportDto.BusinessCaseNames.TRINKGELD_AG
            DsfinvkExportDto.BusinessCaseTypes.PFAND -> "Pfand"
            DsfinvkExportDto.BusinessCaseTypes.PFAND_RUECKZAHLUNG -> "Pfandrückgabe"
            DsfinvkExportDto.BusinessCaseTypes.FORDERUNGSENTSTEHUNG -> "Forderungsentstehung"
            DsfinvkExportDto.BusinessCaseTypes.FORDERUNGSAUFLOESUNG -> "Forderungsauflösung"
            else -> gvTyp
        }

    /**
     * Generates lines.csv row DTOs from Order items using BonposRowDto.
     *
     * Each order item creates a separate BonposRowDto with positive amounts.
     * Uses GV_TYP = "Umsatz" for standard sales.
     */
    internal fun generateOrderLineItems(
        period: DsfinvkPeriod,
        orders: List<DsfinvkOrder>,
        zBons: List<ZBonRecord>,
        cashRegisterId: String,
        orderLineTerminals: OrderLineTerminals,
    ): List<DsfinvkExportDto.BonposRowDto> {
        return orders.flatMap { (order, items) ->
            val zBon = orderClosingFor(order, zBons) ?: return@flatMap emptyList()

            var lineNumber = 1
            items.map { item ->
                val product = productOf(period, item)
                val finalPrice = item.finalPrice.toBigDecimal()
                // Round-3 BPOS-2/3: an ordered line mirrors the goods classification (a Pfand
                // line is a Pfand movement, not "Umsatz"), and Tz. 4.2.5 puts the sign in MENGE
                // — STK_BR stays the positive (Grund)Preis even for a deposit-return line.
                val gvTyp = determineGvTyp(product)
                val row =
                    DsfinvkExportDto.BonposRowDto(
                        zKasseId = cashRegisterId,
                        zErstellung = formatDateTime(zBon.createdAt),
                        zNr = zBon.zbonNummer,
                        bonId = bonIdForOrder(order.id),
                        posZeile = lineNumber.toString(),
                        gutscheinNr = null,
                        artikeltext = product.name,
                        posTerminalId = orderLineTerminals.of(item),
                        gvTyp = gvTyp,
                        gvName = determineGvName(gvTyp),
                        inhaus = if (!item.takeAway) "1" else "0",
                        pStorno = "0",
                        agenturId = null,
                        artNr = product.id.toString(),
                        gtin = null,
                        warengrId = product.categoryId.toString(),
                        warengr = product.categoryName,
                        menge = if (finalPrice.signum() < 0) "-1.000" else "1.000",
                        faktor = "1.000",
                        einheit = "Stk",
                        stkBr = finalPrice.abs().toDecimalString(),
                    )
                lineNumber++
                row
            }
        }
    }

    /**
     * Generates lines.csv row DTOs from Cancellations using BonposRowDto.
     *
     * Each cancellation references one OrderItem. Creates a single BonposRowDto
     * with negative amount representing the cancelled item.
     */
    internal fun generateCancellationLineItems(
        period: DsfinvkPeriod,
        cancellations: List<DsfinvkCancellation>,
        zBons: List<ZBonRecord>,
        cashRegisterId: String,
        orderLineTerminals: OrderLineTerminals,
        /** BON_ID → attributed TERMINAL_ID; the till of an orderless cancelled item (its own Bon's signer). */
        bonTerminalIds: Map<String, String>,
    ): List<DsfinvkExportDto.BonposRowDto> {
        // M2: the batch is ONE Vorgang, so its lines are numbered 1..N within it — exactly as
        // generateOrderLineItems numbers an order's lines.
        return cancellations.groupBy(::cancellationBatchKey).flatMap { (batchKey, batch) ->
            batch
                .sortedBy { it.cancellation.id }
                .withIndex()
                .mapNotNull { (index, row) ->
                    val (cancellation, item) = row
                    val zBon = cancellationClosingFor(cancellation, zBons) ?: return@mapNotNull null
                    val product = productOf(period, item)
                    val finalPrice = item.finalPrice.toBigDecimal()

                    DsfinvkExportDto.BonposRowDto(
                        zKasseId = cashRegisterId,
                        zErstellung = formatDateTime(zBon.createdAt),
                        zNr = zBon.zbonNummer,
                        bonId = bonIdForCancellationBatch(batchKey),
                        posZeile = (index + 1).toString(),
                        gutscheinNr = null,
                        artikeltext = product.name,
                        posTerminalId = orderLineTerminals.of(item, orderlessFallback = bonTerminalIds[bonIdForCancellationBatch(batchKey)]),
                        // The reversing record mirrors the ordered line's classification — a Pfand
                        // line's cancellation is a Pfand reversal, not an "Umsatz" (audit BPOS-15).
                        gvTyp = determineGvTyp(product),
                        gvName = determineGvName(determineGvTyp(product)),
                        inhaus = if (!item.takeAway) "1" else "0",
                        pStorno = "0",
                        agenturId = null,
                        artNr = product.id.toString(),
                        gtin = null,
                        warengrId = product.categoryId.toString(),
                        warengr = product.categoryName,
                        // Reversal of the ordered line: MENGE carries the sign (Tz. 4.2.5, BPOS-5);
                        // arithmetic negation — the old "-${'$'}{...}" string prefix produced the
                        // unparseable --0,25 for deposit-return lines (H13a).
                        menge = if (finalPrice.signum() > 0) "-1.000" else "1.000",
                        faktor = "1.000",
                        einheit = "Stk",
                        stkBr = finalPrice.abs().toDecimalString(),
                    )
                }
        }
    }

    /**
     * itemamounts.csv (Bonpos_Preisfindung) — intentionally EMPTY (header-only file).
     *
     * Tz. 3.1.1.2: Preisfindungs-Einträge are required only where "der Preis in der Datei
     * Bonpos bereits der rabattierte Preis ist. Wenn der Rabatt über eine separate Buchung
     * abgebildet wird, muss kein Eintrag erfolgen." This POS books every Entgeltminderung
     * as a separate Bonpos Rabatt line (Tz. 4.2.4 first form) — emitting Preisfindung rows
     * IN ADDITION represented the same reduction in two mutually exclusive schemes and made
     * per-position reconciliation flag every discounted item (audit BPOS-8; the old rows
     * also used the invalid TYP "Basispreis", audit H12).
     */
    internal fun generateItemAmounts(
        period: DsfinvkPeriod,
        zBons: List<ZBonRecord>,
        cashRegisterId: String,
        orders: List<DsfinvkOrder> = emptyList(),
        cancellations: List<DsfinvkCancellation> = emptyList(),
    ): List<DsfinvkExportDto.PriceFindingRowDto> {
        val result = mutableListOf<DsfinvkExportDto.PriceFindingRowDto>()

        /**
         * Decomposes ONE pre-discounted line into `Grundpreis` + `Rabatt`, so Σ PF_BRUTTO
         * reconstructs the STK_BR the Bonpos row charges.
         *
         * Uses the SAME `discountRabattAmount` predicate lines.csv/lines_vat.csv/businesscases.csv
         * decide with (round-4 BPOS-1) — its INV-F7 contract is exactly the identity needed here:
         * round2(charged) − Rabatt == round2(finalPrice). Deciding independently is what previously
         * let producers disagree about whether a sub-cent discount exists at all.
         */
        fun decompose(
            item: OrderItemRecord,
            zBon: ZBonRecord,
            bonId: String,
            posZeile: Int,
        ) {
            val rabatt = discountRabattAmount(period, item) ?: return
            val base = chargedUnitPrice(period, item).setScale(2, RoundingMode.HALF_UP)
            val rate = item.vatRate.toBigDecimal()
            val vatKey = DsfinvkExportDto.VatKeyMapping.getVatKey(rate.toDouble())

            fun row(
                typ: String,
                brutto: BigDecimal,
            ) {
                val netto = brutto.divide(BigDecimal.ONE + rate, 5, RoundingMode.HALF_UP)
                val (b2, n2, u2) = roundVatTriple(brutto, netto, brutto - netto)
                result.add(
                    DsfinvkExportDto.PriceFindingRowDto(
                        zKasseId = cashRegisterId,
                        zErstellung = formatDateTime(zBon.createdAt),
                        zNr = zBon.zbonNummer,
                        bonId = bonId,
                        posZeile = posZeile,
                        typ = typ,
                        ustSchluessel = vatKey,
                        pfBrutto = b2.toDecimalString(),
                        pfNetto = n2.toDecimalString(),
                        pfUst = u2.toDecimalString(),
                    ),
                )
            }

            row(DsfinvkExportDto.PriceFindingTypes.BASISPREIS, base)
            row(DsfinvkExportDto.PriceFindingTypes.RABATT, rabatt.negate())
        }

        // BILLS emit nothing: every Entgeltminderung is already booked as its own Bonpos `Rabatt`
        // line, which §3.1.1.2 explicitly exempts — „Wenn der Rabatt über eine separate Buchung
        // abgebildet wird, muss kein Eintrag erfolgen."
        //
        // ORDERS and CANCELLATIONS are the opposite case: their Bonpos rows carry
        // `STK_BR = finalPrice`, already discounted by OrderServiceImpl, with no separate Rabatt
        // line anywhere. That is §3.1.1.2's first sentence — „der Preis in der Datei Bonpos bereits
        // der rabattierte Preis ist" — so the breakdown IS owed, otherwise the reduction is
        // invisible at order level while the same goods show `10,00` + `Rabatt −2,00` on the Beleg.
        orders.forEach { (order, items) ->
            val zBon = orderClosingFor(order, zBons) ?: return@forEach
            // POS_ZEILE must match generateOrderLineItems, which numbers 1..N over the same list.
            items.forEachIndexed { index, item ->
                decompose(item, zBon, bonIdForOrder(order.id), index + 1)
            }
        }

        cancellations.groupBy(::cancellationBatchKey).forEach { (batchKey, batch) ->
            batch.sortedBy { it.cancellation.id }.forEachIndexed { index, (cancellation, item) ->
                val zBon = cancellationClosingFor(cancellation, zBons) ?: return@forEachIndexed
                decompose(item, zBon, bonIdForCancellationBatch(batchKey), index + 1)
            }
        }

        return result
    }

    /**
     * Generates subitems.csv row DTOs from order item extras.
     *
     * Creates sub-item entries for product extras/modifiers attached to order items.
     * Each extra becomes a separate sub-item entry linked to its parent line item.
     */
    internal fun generateSubItems(
        period: DsfinvkPeriod,
        bills: List<DsfinvkBill>,
        zBons: List<ZBonRecord>,
        cashRegisterId: String,
        plans: Map<Long, org.example.project.export.dsfinvk.builder.BonposLinePlan>,
    ): List<DsfinvkExportDto.SubItemRowDto> {
        val zBonMap = zBons.associateBy { it.id }
        val result = mutableListOf<DsfinvkExportDto.SubItemRowDto>()

        bills.forEach { dsfinvkBill ->
            val bill = dsfinvkBill.bill
            val zBon = zBonMap[bill.zbonId]
            val billId = bill.id
            val isBillStorno = dsfinvkBill.isStorno
            val orderItems = sourceItemsOf(period, bill)

            val plan = plans.getValue(billId)
            orderItems.forEachIndexed { _, item ->
                // POS_ZEILE from the lines.csv numbering authority — a raw item index drifted
                // as soon as an earlier item's Rabatt line shifted the numbering (H11/BPOS-3).
                val lineNumber = plan.itemPos(item.id)
                val extras = period.extrasByItem[item.id].orEmpty()

                // Get VAT information for the parent item (extras inherit parent VAT)
                val vatRate = item.vatRate.toBigDecimal()
                val ustKey = DsfinvkExportDto.VatKeyMapping.getVatKey(vatRate.toDouble())

                extras.forEach { extra ->
                    // Calculate VAT breakdown for the snapshotted extra price delta
                    val extraGross = extra.priceDelta.toBigDecimal()
                    val extraNet = extraGross.divide(BigDecimal.ONE + vatRate, 4, RoundingMode.HALF_UP)
                    val extraVat = extraGross - extraNet

                    // For storno: negate
                    val sign = if (isBillStorno) BigDecimal.ONE.negate() else BigDecimal.ONE

                    val (rBrutto, rNetto, rUst) = roundVatTriple(extraGross * sign, extraNet * sign, extraVat * sign)
                    result.add(
                        DsfinvkExportDto.SubItemRowDto(
                            zKasseId = cashRegisterId,
                            zErstellung = zBon?.let { formatDateTime(it.createdAt) } ?: "",
                            zNr = zBon?.zbonNummer ?: 0L,
                            bonId = bonIdForBill(billId),
                            posZeile = lineNumber,
                            ziArtNr = extra.productExtrasId?.toString(),
                            ziGtin = null,
                            ziName = extra.optionName,
                            ziWarengrId = null,
                            ziWarengr = extra.groupName,
                            ziMenge =
                                java.math
                                    .BigDecimal(extra.quantity)
                                    .setScale(3)
                                    .toPlainString(),
                            ziFaktor = "1.00",
                            ziEinheit = "Stk",
                            ziUstSchluessel = ustKey,
                            ziBasispreisBrutto = rBrutto.toDecimalString(),
                            ziBasispreisNetto = rNetto.toDecimalString(),
                            ziBasispreisUst = rUst.toDecimalString(),
                        ),
                    )
                }
            }
        }

        return result
    }

    /**
     * BILL_WIDE promotion shares per VAT rate — the SINGLE math both lines.csv and
     * lines_vat.csv use (H11): weights = Σ finalPrice per rate MINUS that rate's
     * item-specific deductions (A3-3), ALL bill-wide deductions aggregated into ONE
     * largest-remainder apportionment (A3-4, largest-remainder is not additive).
     */
    internal fun billWidePromotionShares(
        orderItems: List<OrderItemRecord>,
        billPromotions: List<BillPromotionRecord>,
    ): Pair<Map<BigDecimal, BigDecimal>, Map<BigDecimal, BigDecimal>> {
        val itemSpecificPromotionsByItemId =
            billPromotions
                .filter { it.orderItemId != null }
                .groupBy { it.orderItemId!! }
        val billWideDeduction =
            billPromotions
                .filter { it.orderItemId == null }
                .fold(BigDecimal.ZERO) { acc, p -> acc + p.deductedAmount.toBigDecimal() }
        val vatGroups = orderItems.groupBy { it.vatRate.toBigDecimal() }
        val weightsByRate =
            vatGroups.mapValues { (_, items) ->
                items.fold(BigDecimal.ZERO) { acc, item ->
                    acc + item.finalPrice.toBigDecimal() -
                        (
                            itemSpecificPromotionsByItemId[item.id]
                                ?.fold(BigDecimal.ZERO) { a, p -> a + p.deductedAmount.toBigDecimal() } ?: BigDecimal.ZERO
                        )
                }
            }
        if (billWideDeduction.compareTo(BigDecimal.ZERO) == 0) {
            return weightsByRate to weightsByRate.mapValues { BigDecimal.ZERO }
        }
        return weightsByRate to PromotionApportionment.apportion(billWideDeduction, weightsByRate)
    }

    /**
     * Pre-discount CHARGED unit base = unitPrice + priced-extras deltas (the ItemExtras
     * snapshots generateSubItems exports) — the exact base OrderServiceImpl discounts:
     * finalPrice = (unitPrice + extrasDelta) * discount (audit H13b).
     */
    internal fun chargedUnitPrice(
        period: DsfinvkPeriod,
        item: OrderItemRecord,
    ): BigDecimal =
        item.unitPrice.toBigDecimal() +
            period.extrasByItem[item.id].orEmpty().sumOf { it.priceDelta.toBigDecimal() * java.math.BigDecimal(it.quantity) }

    /**
     * Round-4 BPOS-1: the SINGLE Rabatt-row predicate shared by lines.csv, lines_vat.csv and
     * businesscases.csv. Returns the 2dp (HALF_UP) Rabatt magnitude in the NATURAL (non-storno)
     * direction, or null when NO Rabatt row must be emitted for this item.
     *
     * Rounding BOTH operands before subtracting is the INV-F7 contract: item(round2 charged) −
     * Rabatt == round2(finalPrice), the value the transactions header sums.
     *
     * Each producer previously carried its own copy: lines.csv rounded both operands, lines_vat
     * compared the RAW difference, businesscases required `> 0`. A sub-cent delta that collapses
     * to 0.00 after rounding made lines.csv skip the row while lines_vat still asked
     * BonposLinePlan for its POS_ZEILE — NoSuchElementException → the WHOLE export aborted.
     * lines.csv is the POS_ZEILE authority, so every child producer MUST decide with this function.
     */
    internal fun discountRabattAmount(
        period: DsfinvkPeriod,
        item: OrderItemRecord,
    ): BigDecimal? {
        if (item.discount.toBigDecimal() >= BigDecimal.ONE) return null
        val amount =
            chargedUnitPrice(period, item)
                .setScale(2, RoundingMode.HALF_UP)
                .subtract(item.finalPrice.toBigDecimal().setScale(2, RoundingMode.HALF_UP))
        return if (amount.compareTo(BigDecimal.ZERO) != 0) amount else null
    }

    /**
     * The order lines [bill] sells, in id order: its own, or for a Storno the original's, since the items stay linked to
     * the bill they were sold on.
     */
    internal fun sourceItemsOf(
        period: DsfinvkPeriod,
        bill: BillRecord,
    ): List<OrderItemRecord> = period.itemsByBill[bill.deletedBillId ?: bill.id].orEmpty()

    /** The promotions applied to [bill], in id order: its own, or for a Storno the original's (a reverse bill has none). */
    internal fun sourcePromotionsOf(
        period: DsfinvkPeriod,
        bill: BillRecord,
    ): List<BillPromotionRecord> = period.promotionsByBill[bill.deletedBillId ?: bill.id].orEmpty()

    /** The order line an item-specific [promotion] targets, from [period], which loads every promoted line. */
    internal fun promotionTargetOf(
        period: DsfinvkPeriod,
        promotion: BillPromotionRecord,
    ): OrderItemRecord {
        val itemId = checkNotNull(promotion.orderItemId) { "bill promotion ${promotion.id} is bill-wide" }
        return period.itemsById[itemId]
            ?: error("DSFinV-K export: order line $itemId (target of bill promotion ${promotion.id}) not loaded with the period")
    }
}
