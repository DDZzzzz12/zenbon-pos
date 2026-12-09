package org.example.project.features.dsfinvk.data.service

import org.example.project.core.domain.dto.dsfinvk.DsfinvkExportDto
import org.example.project.export.dsfinvk.builder.KassenbuchDsfinvkMapping
import org.example.project.features.bill.domain.models.BillRecord
import org.example.project.features.dsfinvk.data.service.DsfinvkBonIds.bonIdForBill
import org.example.project.features.dsfinvk.data.service.DsfinvkBonIds.bonIdForCancellationBatch
import org.example.project.features.dsfinvk.data.service.DsfinvkBonIds.bonIdForOrder
import org.example.project.features.dsfinvk.data.service.DsfinvkBonIds.cancellationBatchKey
import org.example.project.features.dsfinvk.data.service.DsfinvkFormatting.formatDateTime
import org.example.project.features.dsfinvk.data.service.DsfinvkPeriodLookups.cancellationClosingFor
import org.example.project.features.dsfinvk.data.service.DsfinvkPeriodLookups.kassenbuchClosingFor
import org.example.project.features.dsfinvk.data.service.DsfinvkPeriodLookups.orderClosingFor
import org.example.project.features.payment.domain.models.PaymentTypeRecord
import org.example.project.features.voucher.domain.models.VoucherRedeemRecord
import org.example.project.features.zBon.domain.models.ZBonRecord
import org.example.project.utils.formatter.toDecimalString
import org.example.project.utils.toBigDecimal
import java.math.BigDecimal

/**
 * The DSFinV-K `datapayment.csv` (Bonkopf_Zahlarten), `payment.csv` (Z_Zahlart) and `cash_per_currency.csv` rows and the tender helpers.
 *
 * Split out of [DsfinvkExportServiceImpl]; the members are moved verbatim.
 */
internal object DsfinvkPaymentRows {
    /**
     * Generates datapayment.csv row DTOs from payments using BonkopfZahlartenRowDto.
     *
     * Public with `@TestOnlyApi` (not private) so the storno tender-line behavior can be unit-tested
     * without seeding the full ShopInfo/ZBon/VAT graph that [generateExport] requires.
     */
    internal fun generateDataPayments(
        bills: List<DsfinvkBill>,
        zBons: List<ZBonRecord>,
        cashRegisterId: String,
    ): List<DsfinvkExportDto.BonkopfZahlartenRowDto> {
        val zBonMap = zBons.associateBy { it.id }
        val result = mutableListOf<DsfinvkExportDto.BonkopfZahlartenRowDto>()

        bills.forEach { row ->
            val zBon = zBonMap[row.bill.zbonId]
            val billId = row.bill.id

            // A storno reverse bill (deletedBill != null) carries no payment rows of its own —
            // the tender it reverses lives on the refunded source payments (refundedBillId ->
            // this reverse bill). DSFinV-K Tz. 4.2.x represents a Belegstorno via BON_STORNO=1
            // + inverted amounts, so the reverse Beleg must emit the NEGATED tender lines. This
            // is the only place datapayment.csv rows are produced, so emit them here — otherwise
            // a fully-reversed sale keeps its positive tender with no offsetting line. The
            // tenders are those refunded source payments for a Storno, the own ones otherwise.
            val isStorno = row.isStorno
            val payments = row.tenders

            // A voucher redemption is NOT a tender (C1): its amount lives in the negative
            // key-5 GV rows. A Bon settled entirely by voucher gets the single „Keine"/0 row
            // the spec reserves for „vollständig mit ... Gutschein bezahlte Leistung"
            // (Anhang D; official example V_2_3_02 Bsp. 2.2).
            // 4c: a receivable leg is excluded for the same reason a voucher leg is — it is not a
            // tender. Without this it would reach the loop below and export ZAHLART_TYP „Keine"
            // carrying the full amount: a no-tender row with money on it.
            val tenderPayments = payments.filterNot { it.isVoucher || it.createsReceivable }
            if (tenderPayments.isEmpty() && payments.isNotEmpty()) {
                result.add(
                    DsfinvkExportDto.BonkopfZahlartenRowDto(
                        zKasseId = cashRegisterId,
                        zErstellung = zBon?.let { formatDateTime(it.createdAt) } ?: "",
                        zNr = zBon?.zbonNummer ?: 0L,
                        bonId = bonIdForBill(billId),
                        zahlartTyp = DsfinvkExportDto.PaymentTypes.KEINE,
                        zahlartName = "Keine",
                        zahlwaehCode = null,
                        zahlwaehBetrag = null,
                        basiswaehBetrag = "0.00",
                    ),
                )
            }

            tenderPayments.forEach { payment ->
                // Determine payment type per DSFinV-K
                val paymentType = row.tenderTypes.getValue(payment.paymentTypeId)
                val zahlartTyp = mapPaymentType(paymentType)
                val amount = if (isStorno) payment.amount.toBigDecimal().negate() else payment.amount.toBigDecimal()

                result.add(
                    DsfinvkExportDto.BonkopfZahlartenRowDto(
                        zKasseId = cashRegisterId,
                        zErstellung = zBon?.let { formatDateTime(it.createdAt) } ?: "",
                        zNr = zBon?.zbonNummer ?: 0L,
                        bonId = bonIdForBill(billId),
                        zahlartTyp = zahlartTyp,
                        zahlartName = paymentType.name,
                        zahlwaehCode = payment.currency.takeIf { it != "EUR" },
                        zahlwaehBetrag = amount.toDecimalString().takeIf { payment.currency != "EUR" },
                        basiswaehBetrag = amount.toDecimalString(),
                    ),
                )
            }
        }

        return result
    }

    /**
     * Generates ZAHLART_TYP="Keine" payment rows for AV-type transactions.
     * DSFinV-K Tz. 4.1.1: All AV-prefixed types (except AVTraining) must use ZAHLART_TYP="Keine".
     */
    internal fun generateAvPayments(
        orders: List<DsfinvkOrder>,
        cancellations: List<DsfinvkCancellation>,
        kassenbuchEntries: List<DsfinvkKassenbuchEntry>,
        zBons: List<ZBonRecord>,
        cashRegisterId: String,
        /** Every payment type, inactive ones included: a Kassenbuch cash tender is named after the shop's cash type. */
        paymentTypes: Collection<PaymentTypeRecord>,
    ): List<DsfinvkExportDto.BonkopfZahlartenRowDto> {
        val result = mutableListOf<DsfinvkExportDto.BonkopfZahlartenRowDto>()

        orders.forEach { (order) ->
            val zBon = orderClosingFor(order, zBons) ?: return@forEach
            result.add(
                DsfinvkExportDto.BonkopfZahlartenRowDto(
                    zKasseId = cashRegisterId,
                    zErstellung = formatDateTime(zBon.createdAt),
                    zNr = zBon.zbonNummer,
                    bonId = bonIdForOrder(order.id),
                    zahlartTyp = DsfinvkExportDto.PaymentTypes.KEINE,
                    zahlartName = "Keine",
                    zahlwaehCode = null,
                    zahlwaehBetrag = null,
                    basiswaehBetrag = "0.00",
                ),
            )
        }

        // M2: one tender row per VORGANG (Anhang B: an AV* Vorgang carries only Zahlart "Keine"),
        // so the batch gets one row, not one per cancelled line.
        cancellations.groupBy(::cancellationBatchKey).forEach { (batchKey, batch) ->
            val cancellation = batch.minBy { it.cancellation.id }.cancellation
            val zBon = cancellationClosingFor(cancellation, zBons) ?: return@forEach
            result.add(
                DsfinvkExportDto.BonkopfZahlartenRowDto(
                    zKasseId = cashRegisterId,
                    zErstellung = formatDateTime(zBon.createdAt),
                    zNr = zBon.zbonNummer,
                    bonId = bonIdForCancellationBatch(batchKey),
                    zahlartTyp = DsfinvkExportDto.PaymentTypes.KEINE,
                    zahlartName = "Keine",
                    zahlwaehCode = null,
                    zahlwaehBetrag = null,
                    basiswaehBetrag = "0.00",
                ),
            )
        }

        val cashName = if (kassenbuchEntries.isEmpty()) DsfinvkExportDto.PaymentTypes.BAR else cashTenderName(paymentTypes)
        kassenbuchEntries.forEach { entry ->
            val zBon =
                kassenbuchClosingFor(entry.header, zBons)
                    ?: return@forEach
            // Cash movements are „Beleg" and carry their signed Bar tender (official examples
            // V_2_3_05/06: Privateinlage +1000/Bar, Geldtransit −4200/Bar — audit H2); only the
            // informational AVSonstige snapshots keep Zahlart „Keine"/0,00 (Anhang B: AV types
            // allow only „Keine").
            val isBeleg =
                KassenbuchDsfinvkMapping.getBonTyp(entry.header.entryType) ==
                    DsfinvkExportDto.ReceiptTypes.BELEG
            result.add(
                DsfinvkExportDto.BonkopfZahlartenRowDto(
                    zKasseId = cashRegisterId,
                    zErstellung = formatDateTime(zBon.createdAt),
                    zNr = zBon.zbonNummer,
                    bonId = KassenbuchDsfinvkMapping.generateBonId(entry.header.id),
                    zahlartTyp = if (isBeleg) DsfinvkExportDto.PaymentTypes.BAR else DsfinvkExportDto.PaymentTypes.KEINE,
                    zahlartName = if (isBeleg) cashName else "Keine",
                    zahlwaehCode = null,
                    zahlwaehBetrag = null,
                    basiswaehBetrag = if (isBeleg) entry.header.totalAmount.toDecimalString() else "0.00",
                ),
            )
        }

        return result
    }

    /**
     * ZAHLART_NAME of a Kassenbuch cash tender: the stored name of the shop's cash payment type —
     * the same name its cash bills carry — so a closing lists cash ONCE in payment.csv instead of
     * once as the operator's "BAR" (bills) and again as a hardcoded "Bar" (Kassenbuch) (F54 #3).
     * Prefers the active cash type with the lowest id; falls back to the canonical [DsfinvkExportDto.PaymentTypes.BAR]
     * only when the shop has no cash payment type at all. ZAHLART_TYP is unaffected.
     */
    internal fun cashTenderName(paymentTypes: Collection<PaymentTypeRecord>): String {
        val cashTypes =
            paymentTypes
                .filter { it.isCash && !it.isVoucher }
                .sortedBy { it.id }
        return (cashTypes.firstOrNull { it.isActive } ?: cashTypes.firstOrNull())?.name
            ?: DsfinvkExportDto.PaymentTypes.BAR
    }

    /**
     * Maps payment type to DSFinV-K ZAHLART_TYP using the isVoucher and isCash flags.
     */
    private fun mapPaymentType(paymentType: PaymentTypeRecord): String {
        // Voucher payments: mapped to "Keine" — voucher redemption is a GV_TYP
        // (MehrzweckgutscheinEinloesung), not a payment method (DSFinV-K Anhang D)
        // 4c: settling "auf Rechnung" moves no money, so it is not a payment method either —
        // Anhang D's answer for that is „Keine", the same one a voucher gets.
        if (paymentType.createsReceivable) return DsfinvkExportDto.PaymentTypes.KEINE
        if (paymentType.isVoucher) return DsfinvkExportDto.PaymentTypes.KEINE
        if (paymentType.isCash) return DsfinvkExportDto.PaymentTypes.BAR
        return when (paymentType.name.uppercase()) {
            "CARD", "EC", "KARTE", "ECKARTE", "EC-KARTE" -> DsfinvkExportDto.PaymentTypes.EC_KARTE
            "CREDIT", "KREDITKARTE" -> DsfinvkExportDto.PaymentTypes.KREDITKARTE
            else -> DsfinvkExportDto.PaymentTypes.UNBAR
        }
    }

    /**
     * payment.csv (Z_Zahlart) derived from the emitted Bonkopf_Zahlarten rows, so the
     * closing identity Σ(Z_Zahlart) == Σ(datapayment) == Z_SE_ZAHLUNGEN holds by
     * construction (audit KABS-2/4 — the old ZBonPaymentSummary source disagreed with the
     * Einzelaufzeichnung on vouchers and Kassenbuch tenders). AVTraining tenders are
     * excluded per Anhang B („keine Auswirkungen auf den Kassenabschluss", audit H6);
     * zero-value „Keine" markers are not Zahlarten of the closing.
     */
    internal fun generatePaymentSummaries(
        zBons: List<ZBonRecord>,
        cashRegisterId: String,
        dataPayments: List<DsfinvkExportDto.BonkopfZahlartenRowDto>,
        trainingBonIds: Set<String>,
    ): List<DsfinvkExportDto.ZZahlartRowDto> =
        zBons.flatMap { zBon ->
            dataPayments
                .asSequence()
                .filter { it.zNr == zBon.zbonNummer && it.bonId !in trainingBonIds }
                .groupBy { it.zahlartTyp to it.zahlartName }
                .map { (key, rows) ->
                    DsfinvkExportDto.ZZahlartRowDto(
                        zKasseId = cashRegisterId,
                        zErstellung = formatDateTime(zBon.createdAt),
                        zNr = zBon.zbonNummer,
                        zahlartTyp = key.first,
                        zahlartName = key.second,
                        zZahlartBetrag = rows.sumOf { BigDecimal(it.basiswaehBetrag) }.toDecimalString(),
                    )
                }.filterNot {
                    it.zahlartTyp == DsfinvkExportDto.PaymentTypes.KEINE &&
                        BigDecimal(it.zZahlartBetrag).signum() == 0
                }
        }

    /**
     * cash_per_currency.csv (Z_Waehrungen) — Tz. 3.3.3: „In dieser Datei wird für jede
     * Währung der erfasste Bargeldbestand als Summe dargestellt. Damit stellt diese Datei
     * eine jederzeitige Kassensturzfähigkeit her." This is the closing CASH BALANCE the
     * Z-Bon already computes (opening + Kassenbuch movements + cash revenue) — never a
     * tender total across all payment types (audit C2). Single-currency system → exactly
     * one EUR row per closing.
     */
    internal fun generateCashPerCurrency(
        zBons: List<ZBonRecord>,
        cashRegisterId: String,
    ): List<DsfinvkExportDto.ZWaehrungenRowDto> =
        zBons.map { zBon ->
            DsfinvkExportDto.ZWaehrungenRowDto(
                zKasseId = cashRegisterId,
                zErstellung = formatDateTime(zBon.createdAt),
                zNr = zBon.zbonNummer,
                zahlartWaeh = "EUR",
                zahlartBetragWaeh = zBon.closingBalance.toDecimalString(),
            )
        }

    /**
     * Round-5 INV-2: the SINGLE authority for which `VoucherRedeem` rows a Beleg emits as Bonpos
     * lines. Both Bonpos producers ([generateLineItems] and [generateLineVatsInternal]) MUST
     * resolve through this function — sourcing differently in only one of them leaves lines.csv
     * and lines_vat.csv disagreeing on POS_ZEILE.
     *
     * **Non-storno** (a sale): the redemptions tendered on this bill, unchanged.
     *
     * **Storno**: a reverse Beleg emits exactly the redemptions that its own refund actually
     * reversed — i.e. those stamped `reversedByBill == this bill` by `BillServiceImpl.deleteBill`.
     *
     * The storno set is therefore the union of (a) this bill's source-side redemptions with NO
     * stamp and (b) redemptions stamped with this bill's id.
     *
     * Branch (a) is a defensive fallback, NOT load-bearing — do not widen it. `deleteBill` writes
     * `payment.refundedBillId` and `redeem.reversedByBill` in the same loop body, `refundedBillId`
     * has a single writer in the whole server, and `V77__release_core_features.sql` backfilled every
     * pre-existing refunded row, so an unstamped-but-reversed redemption does not occur in
     * production data; (a) is exercised only by hand-built test fixtures. It is kept because it
     * fails in the safe direction: it can only admit a row whose header also nets it.
     *
     * **Widening (a) to "the source bill's redemptions" would re-introduce the INV-2 phantom
     * Bonpos** — and `distinctBy` would mask it rather than surface it. That `distinctBy` is
     * belt-and-braces only: the branches are disjoint by construction (a requires NULL, b requires
     * an FK match) and `Payment.voucherRedeem` is a 1:1 back-reference, so it provably drops
     * nothing for any DB state today. Sorted by id for a deterministic POS_ZEILE order shared by
     * both producers.
     */
    internal fun redemptionsForBeleg(
        period: DsfinvkPeriod,
        bill: BillRecord,
    ): List<VoucherRedeemRecord> {
        val onSourceBill = sourceRedemptionsOf(period, bill)
        if (bill.deletedBillId == null) return onSourceBill
        val legacyUnstamped = onSourceBill.filter { it.reversedByBillId == null }
        val reversedByThisBeleg = period.reversedRedemptionsByBill[bill.id].orEmpty()
        return (legacyUnstamped + reversedByThisBeleg)
            .distinctBy { it.id }
            .sortedBy { it.id }
    }

    /**
     * The redemptions tendered on [bill]'s source bill (the original for a Storno), in payment id order: each voucher
     * payment's single redemption (`Payment.voucherRedeem`; a payment with none or several contributes nothing).
     */
    internal fun sourceRedemptionsOf(
        period: DsfinvkPeriod,
        bill: BillRecord,
    ): List<VoucherRedeemRecord> =
        period.paymentsByBill[bill.deletedBillId ?: bill.id]
            .orEmpty()
            .filter { it.isVoucher }
            .mapNotNull { period.redemptionsByPayment[it.id] }

    /**
     * The part of [bill] settled "auf Rechnung" — the customer owes it, no money moved (slice 4c).
     *
     * Structurally the AR twin of [voucherTenderTotal]: both are legs that are **not a tender**, so
     * both are netted out of `UMS_BRUTTO`, both add a negative key-5 decomposition row so
     * Σ(transactions_vat) still equals the header, and both are excluded from the Zahlarten rows.
     * They differ only in the business case — `Forderungsentstehung` against
     * `MehrzweckgutscheinEinloesung` — and in why the money is absent.
     *
     * Soll-Versteuerung (spec §5.4): the VAT is booked at the sale, so the real key rows stay and
     * only the deferred gross is decomposed to key 5. Under Ist it would be the other way round;
     * this system does not support Ist.
     */
    internal fun receivableTenderTotal(bill: DsfinvkBill): BigDecimal =
        signedTenderTotal(bill.isStorno, bill.tenders.filter { it.createsReceivable }.map { it.amount.toBigDecimal() })

    /** The sum of a Beleg's tender [amounts] of one kind, negated on a Storno (whose tenders are the refunded ones). */
    private fun signedTenderTotal(
        isStorno: Boolean,
        amounts: List<BigDecimal>,
    ): BigDecimal {
        val sum = amounts.sumOf { it }
        return if (isStorno) sum.negate() else sum
    }

    /**
     * The amount of the single Forderungsauflösung line of a clearing bill, or null when [bill]
     * clears no sales invoice (slice 4c-2c). ONE definition shared by lines, lines_vat,
     * transactions_vat and businesscases so the four cannot disagree (T9-5).
     */
    internal fun clearingLineAmount(bill: BillRecord): BigDecimal? = bill.clearsSalesInvoiceId?.let { bill.billAmount.toBigDecimal() }

    /**
     * Signed voucher-tender total of a bill's payment rows. A Mehrzweckgutschein redemption
     * is a negative key-5 Geschäftsvorfall, not a tender (Anhang D „Keine"; official example
     * V_2_3_02) — UMS_BRUTTO, transactions_vat and datapayment all net it consistently.
     */
    internal fun voucherTenderTotal(bill: DsfinvkBill): BigDecimal =
        signedTenderTotal(bill.isStorno, bill.tenders.filter { it.isVoucher }.map { it.amount.toBigDecimal() })
}
