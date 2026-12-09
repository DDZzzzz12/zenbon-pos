package org.example.project.features.dsfinvk.data.service

import org.example.project.core.domain.dto.dsfinvk.DsfinvkExportDto
import org.example.project.export.dsfinvk.builder.KassenbuchDsfinvkMapping
import org.example.project.features.bill.domain.models.BillRecord
import org.example.project.features.dsfinvk.data.service.DsfinvkBonIds.BonNrRanges
import org.example.project.features.dsfinvk.data.service.DsfinvkBonIds.bonIdForBill
import org.example.project.features.dsfinvk.data.service.DsfinvkBonIds.bonIdForCancellationBatch
import org.example.project.features.dsfinvk.data.service.DsfinvkBonIds.bonIdForOrder
import org.example.project.features.dsfinvk.data.service.DsfinvkBonIds.cancellationBatchKey
import org.example.project.features.dsfinvk.data.service.DsfinvkFormatting.formatDateTime
import org.example.project.features.dsfinvk.data.service.DsfinvkLineItemRows.determineBonTyp
import org.example.project.features.dsfinvk.data.service.DsfinvkPaymentRows.receivableTenderTotal
import org.example.project.features.dsfinvk.data.service.DsfinvkPaymentRows.voucherTenderTotal
import org.example.project.features.dsfinvk.data.service.DsfinvkPeriodLookups.cancellationClosingFor
import org.example.project.features.dsfinvk.data.service.DsfinvkPeriodLookups.cancellationTseOf
import org.example.project.features.dsfinvk.data.service.DsfinvkPeriodLookups.employeeDisplayName
import org.example.project.features.dsfinvk.data.service.DsfinvkPeriodLookups.employeeOf
import org.example.project.features.dsfinvk.data.service.DsfinvkPeriodLookups.orderClosingFor
import org.example.project.features.dsfinvk.data.service.DsfinvkPeriodLookups.sessionOf
import org.example.project.features.dsfinvk.data.service.DsfinvkPeriodLookups.tseOf
import org.example.project.features.zBon.domain.models.ZBonRecord
import org.example.project.utils.formatter.toDecimalString
import org.example.project.utils.toBigDecimal
import org.slf4j.LoggerFactory
import java.math.BigDecimal

/**
 * The DSFinV-K `transactions.csv` (Bonkopf) rows of bills, orders and cancellations, their BON_NR and closing order.
 *
 * Split out of [DsfinvkExportServiceImpl]; the members are moved verbatim.
 */
internal object DsfinvkTransactionRows {
    private val logger = LoggerFactory.getLogger(DsfinvkExportServiceImpl::class.java)

    /**
     * Generates transactions.csv row DTOs from bills using BonkopfRowDto.
     */
    internal fun generateTransactions(
        period: DsfinvkPeriod,
        bills: List<DsfinvkBill>,
        zBons: List<ZBonRecord>,
        cashRegisterId: String,
    ): List<DsfinvkExportDto.BonkopfRowDto> {
        val zBonMap = zBons.associateBy { it.id }

        return bills.map { row ->
            val bill = row.bill
            val zBon = zBonMap[bill.zbonId]
            val isStorno = row.isStorno
            val voucherTender = voucherTenderTotal(row)
            val session = sessionOf(period, "bill", bill.id, bill.tableSessionId)
            val customer =
                session.customerId?.let { id ->
                    period.customers[id]
                        ?: error("DSFinV-K export: customer $id of table session ${session.id} not loaded with the period")
                }
            val employee = employeeOf(period, "bill", bill.id, bill.employeeId)

            // Determine BON_TYP based on training mode and storno status
            val bonTyp = determineBonTyp(bill, isStorno)

            DsfinvkExportDto.BonkopfRowDto(
                zKasseId = cashRegisterId,
                zErstellung = zBon?.let { formatDateTime(it.createdAt) } ?: "",
                zNr = zBon?.zbonNummer ?: 0L,
                bonId = bonIdForBill(bill.id),
                bonNr = bonNrForBill(bill.id, bill.billNumber),
                bonTyp = bonTyp,
                bonName =
                    when {
                        bill.isTraining -> "Training"
                        isStorno -> "Storno"
                        else -> null
                    },
                terminalId = null, // filled by DsfinvkTerminalAttribution from the signing ClientID (Anhang E p. 85)
                bonStorno = if (isStorno) "1" else "0",
                // BON_START is the first ERFASSUNG in the Vorgang (Anhang E p. 85), which is the
                // first order — not `bill.startTime`, which mirrors `tableSession.startTime`, i.e.
                // the moment a waiter tapped the table with nothing yet captured. Anhang E p. 85: it
                // „entspricht nicht TSE_TA_START" either — it is the till's own capture time.
                //
                // Keyed on the SESSION, not the bill: under Tz. 2.7.1 „können Bestellungen auch auf
                // mehrere Rechnungen verteilt sein", so every split bill of one session shares the
                // moment that session's ordering began (the tie back to the orders is
                // ABRECHNUNGSKREIS). Not filtered to the export window: an order placed before the
                // window still began this Vorgang (the period reads every order of the session).
                bonStart = formatDateTime(period.firstOrderTimeBySession[bill.tableSessionId] ?: bill.startTime),
                bonEnde = formatDateTime(bill.endTime),
                bedienerId = employee.employeeNumber,
                bedienerName = employeeDisplayName(employee),
                // UMS_BRUTTO is the DSFinV-K receipt gross: the sum of ALL Bonpos on the Bon, which
                // must reconcile with Σ(lines_vat.POS_BRUTTO) for this BON_ID (H3). Compose it the
                // same way the paid total is validated in BillServiceImpl (billAmount −
                // promotionAmount + tips):
                //  - billAmount already reflects the discounted item finalPrices (Σ finalPrice), so
                //    line discounts must NOT be netted here — they're inside billAmount.
                //  - promotions are NOT in billAmount and lines_vat emits a negative promotion row,
                //    so they must be subtracted to match.
                //  - the tip is a separate Bonpos that lines_vat/lines already emit, so it must be
                //    added. Its VAT treatment depends on the RECIPIENT: an EMPLOYEE tip
                //    (TrinkgeldAN) is non-taxable and books at UST_SCHLUESSEL=5 "Nicht steuerbar"
                //    (NOT "steuerfrei"/key 6), whereas an OWNER tip (TrinkgeldAG) is TAXABLE and is
                //    apportioned across the item VAT rates by apportionOwnerTip — it reaches key 5
                //    only on an ITEM-LESS bill, where no supply exists whose rate it could follow.
                //    UMS_BRUTTO is the same either way; only the per-key split differs.
                //  - a Mehrzweckgutschein redemption is a NEGATIVE key-5 Geschäftsvorfall, not a
                //    tender (C1, official example V_2_3_02 Bsp. 2.2): the voucher-paid share is
                //    netted out, matching the negative redemption line lines.csv already emits.
                // 4c: a receivable is netted out for the same reason the voucher share is — the
                // header reports money that moved, and none did for the deferred part. A mixed
                // tender therefore reports its CASH share, never 0 (spec §5.2a).
                umsBrutto =
                    (
                        bill.billAmount.toBigDecimal() - bill.promotionAmount.toBigDecimal() + bill.tips.toBigDecimal() -
                            voucherTender - receivableTenderTotal(row)
                    ).toDecimalString(),
                // Round-3 BKOPF-5: export the customer's full name and number when one is
                // attached (was firstName only / null id). Address fields stay null — a
                // separate scope (would need the CustomerAddress join).
                kundeName = customer?.fullName,
                kundeId = customer?.customerNumber,
                kundeTyp = null,
                kundeStrasse = null,
                kundePlz = null,
                kundeOrt = null,
                kundeLand = null,
                kundeUstId = null,
                bonNotiz = bill.deletingReason?.take(255),
            )
        }
    }

    /**
     * The printed bill number as BON_NR (Anhang E p. 84: „entspricht der auf dem Bon
     * gedruckten Nummer"). A bill number without digits cannot satisfy that correspondence —
     * fall back to a reserved range keyed by the entity id (unique, non-zero) and warn.
     */
    private fun bonNrForBill(
        billId: Long,
        billNumber: String,
    ): Long {
        val printed = billNumber.filter { it.isDigit() }.toLongOrNull()
        if (printed == null || printed == 0L) {
            logger.warn(
                "DSFinV-K: bill {} has no numeric printed number '{}' — BON_NR uses the fallback range",
                billId,
                billNumber,
            )
            return BonNrRanges.BILL_FALLBACK + billId
        }
        return printed
    }

    /**
     * Sorts transactions.csv rows chronologically per closing (BON_START, tie-break BON_ID) —
     * the order [generateStammAbschluss] derives Z_START_ID/Z_ENDE_ID from — and asserts
     * BON_NR uniqueness within each closing (Anhang E p. 84). BON_NR is NO LONGER rewritten to
     * a synthetic running sequence: bills carry their printed number, AV rows their reserved
     * [BonNrRanges] (audit BKOPF-5 — the export must match the paper trail).
     */
    internal fun sortTransactionsForClosing(rows: List<DsfinvkExportDto.BonkopfRowDto>): List<DsfinvkExportDto.BonkopfRowDto> {
        // BON_ENDE breaks a BON_START tie before BON_ID does. Under Tz. 2.7.1 a Kassenbeleg's
        // BON_START is its first order's capture time, so the Bestellung and the Kassenbeleg it
        // led to genuinely START at the same instant — and lexical BON_ID ordering would then put
        // "B-…" ahead of the "O-…" it derives from. Among Vorgänge starting together, the one that
        // FINISHED first came first; the order closes at ordering, the bill at payment. BON_ID
        // stays as the final deterministic tie-break.
        val sorted = rows.sortedWith(compareBy({ it.zNr }, { it.bonStart }, { it.bonEnde }, { it.bonId }))
        sorted.groupBy { it.zNr }.forEach { (zNr, closingRows) ->
            val duplicates = closingRows.groupingBy { it.bonNr }.eachCount().filterValues { it > 1 }
            require(duplicates.isEmpty()) {
                "duplicate BON_NR within Kassenabschluss $zNr: ${duplicates.keys.sorted()}"
            }
        }
        return sorted
    }

    /** The `client_id` of the terminal [ownerId] (a [kind] row) records by [terminalId], from [period]; null when none. */
    private fun recordedTerminalCodeOf(
        period: DsfinvkPeriod,
        kind: String,
        ownerId: Long,
        terminalId: Long?,
    ): String? =
        terminalId?.let { id ->
            period.terminals[id]?.clientId
                ?: error("DSFinV-K export: terminal $id of $kind $ownerId not loaded with the period")
        }

    /**
     * The TSE evidence for TERMINAL_ID: per exported Vorgang, its BON_ID, the ClientID a real TSE
     * signed it under, and the terminal the entity itself records. Keyed by the same BON_ID each
     * Bonkopf producer emits — a cancellation batch by its batch key, signed once per batch.
     * Kassenbuch entries and cancellations record no terminal of their own, so only the signature
     * speaks for them.
     */
    internal fun terminalEvidence(
        period: DsfinvkPeriod,
        bills: List<BillRecord>,
        kassenbuchEntries: List<DsfinvkKassenbuchEntry>,
        orders: List<DsfinvkOrder>,
        cancellations: List<DsfinvkCancellation>,
    ): List<DsfinvkTerminalAttribution.Vorgang> {
        val signer = DsfinvkTerminalAttribution::signingClientOf
        return bills.map { bill ->
            DsfinvkTerminalAttribution.Vorgang(
                bonIdForBill(bill.id),
                signer(tseOf(period, "bill", bill.id, bill.tseTransactionId)),
                recordedTerminalCodeOf(period, "bill", bill.id, bill.terminalId),
            )
        } +
            kassenbuchEntries.map { entry ->
                DsfinvkTerminalAttribution.Vorgang(
                    KassenbuchDsfinvkMapping.generateBonId(entry.header.id),
                    signer(tseOf(period, "Kassenbuch entry", entry.header.id, entry.header.tseTransactionId)),
                    null,
                )
            } +
            orders.map { (order) ->
                DsfinvkTerminalAttribution.Vorgang(
                    bonIdForOrder(order.id),
                    signer(tseOf(period, "order", order.id, order.tseTransactionId)),
                    recordedTerminalCodeOf(period, "order", order.id, order.terminalId),
                )
            } +
            cancellations.groupBy(::cancellationBatchKey).map { (batchKey, batch) ->
                DsfinvkTerminalAttribution.Vorgang(
                    bonIdForCancellationBatch(batchKey),
                    signer(cancellationTseOf(period, batch.minBy { it.cancellation.id }.cancellation)),
                    null,
                )
            }
    }

    // ============================================
    // Order & Cancellation DSFinV-K Export Methods
    // ============================================

    /**
     * Generates transactions.csv row DTOs from Orders using BonkopfRowDto.
     *
     * Orders use BON_TYP = "AVBestellung" (or "AVTraining" if training mode).
     * These are non-fiscal transactions excluded from Z-Bon aggregation.
     */
    internal fun generateOrderTransactions(
        period: DsfinvkPeriod,
        orders: List<DsfinvkOrder>,
        zBons: List<ZBonRecord>,
        cashRegisterId: String,
    ): List<DsfinvkExportDto.BonkopfRowDto> {
        return orders.mapNotNull { (order) ->
            val zBon = orderClosingFor(order, zBons) ?: return@mapNotNull null
            val employee = employeeOf(period, "order", order.id, order.employeeId)

            DsfinvkExportDto.BonkopfRowDto(
                zKasseId = cashRegisterId,
                zErstellung = formatDateTime(zBon.createdAt),
                zNr = zBon.zbonNummer,
                bonId = bonIdForOrder(order.id),
                bonNr = BonNrRanges.ORDER + order.id,
                bonTyp = if (order.isTraining) "AVTraining" else "AVBestellung",
                bonName = if (order.isTraining) "Training" else "Bestellung",
                terminalId = null, // filled by DsfinvkTerminalAttribution from the signing ClientID (Anhang E p. 85)
                bonStorno = "0",
                bonStart = formatDateTime(order.orderTime),
                bonEnde = formatDateTime(order.orderTime),
                bedienerId = employee.employeeNumber,
                bedienerName = employeeDisplayName(employee),
                umsBrutto = order.orderTotal.toBigDecimal().toDecimalString(),
                kundeName = null,
                kundeId = null,
                kundeTyp = null,
                kundeStrasse = null,
                kundePlz = null,
                kundeOrt = null,
                kundeLand = null,
                kundeUstId = null,
                bonNotiz = null,
            )
        }
    }

    /**
     * Generates transactions.csv row DTOs from Cancellations using BonkopfRowDto.
     *
     * Cancellations use BON_TYP = "AVBestellung" with negative amounts.
     * Each cancellation is an independent TSE-signed transaction.
     */
    internal fun generateCancellationTransactions(
        period: DsfinvkPeriod,
        cancellations: List<DsfinvkCancellation>,
        zBons: List<ZBonRecord>,
        cashRegisterId: String,
    ): List<DsfinvkExportDto.BonkopfRowDto> {
        // M2: ONE Vorgang per cancel action, carrying that action's N lines — mirroring
        // generateOrderTransactions, which emits one Vorgang per order. UMS_BRUTTO is the
        // batch total, so it matches the single signed payload covering all its lines.
        return cancellations.groupBy(::cancellationBatchKey).mapNotNull { (batchKey, rows) ->
            val batch = rows.map { it.cancellation }
            val first = batch.minBy { it.id }
            val zBon = cancellationClosingFor(first, zBons) ?: return@mapNotNull null
            val employee = employeeOf(period, "cancellation", first.id, first.employeeId)

            val amount = rows.fold(java.math.BigDecimal.ZERO) { acc, c -> acc + c.item.finalPrice.toBigDecimal() }

            DsfinvkExportDto.BonkopfRowDto(
                zKasseId = cashRegisterId,
                zErstellung = formatDateTime(zBon.createdAt),
                zNr = zBon.zbonNummer,
                bonId = bonIdForCancellationBatch(batchKey),
                bonNr = BonNrRanges.CANCELLATION + first.id,
                bonTyp = if (first.isTraining) "AVTraining" else "AVBestellung",
                bonName = if (first.isTraining) "Training-Storno" else "Storno",
                terminalId = null, // filled by DsfinvkTerminalAttribution from the signing ClientID (Anhang E p. 85)
                bonStorno = "0",
                bonStart = formatDateTime(batch.minOf { it.createdAt }),
                bonEnde = formatDateTime(batch.maxOf { it.createdAt }),
                bedienerId = employee.employeeNumber,
                bedienerName = employeeDisplayName(employee),
                umsBrutto = amount.negate().toDecimalString(),
                kundeName = null,
                kundeId = null,
                kundeTyp = null,
                kundeStrasse = null,
                kundePlz = null,
                kundeOrt = null,
                kundeLand = null,
                kundeUstId = null,
                bonNotiz = first.reason?.take(255),
            )
        }
    }
}
