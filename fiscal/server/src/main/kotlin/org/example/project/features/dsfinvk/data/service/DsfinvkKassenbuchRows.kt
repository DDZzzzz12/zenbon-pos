package org.example.project.features.dsfinvk.data.service

import kotlinx.datetime.toInstant
import org.example.project.core.domain.dto.dsfinvk.DsfinvkExportDto
import org.example.project.core.domain.enums.setup.TseMode
import org.example.project.core.domain.enums.tse.TseEntityType
import org.example.project.export.dsfinvk.builder.KassenbuchDsfinvkMapping
import org.example.project.export.dsfinvk.builder.KassenbuchTaxClassifier
import org.example.project.features.dsfinvk.data.service.DsfinvkBonIds.BonNrRanges
import org.example.project.features.dsfinvk.data.service.DsfinvkFormatting.formatDateTime
import org.example.project.features.dsfinvk.data.service.DsfinvkFormatting.formatTseLogTime
import org.example.project.features.dsfinvk.data.service.DsfinvkPeriodLookups.employeeDisplayName
import org.example.project.features.dsfinvk.data.service.DsfinvkPeriodLookups.employeeOf
import org.example.project.features.dsfinvk.data.service.DsfinvkPeriodLookups.kassenbuchClosingFor
import org.example.project.features.dsfinvk.data.service.DsfinvkPeriodLookups.tseOf
import org.example.project.features.dsfinvk.data.service.DsfinvkStammdatenRows.tseIdFor
import org.example.project.features.dsfinvk.data.service.DsfinvkTransactionTseRows.openTanrOf
import org.example.project.features.dsfinvk.data.service.DsfinvkTransactionTseRows.resolveTseTaFehler
import org.example.project.features.dsfinvk.data.service.DsfinvkTransactionTseRows.supersededRowsFor
import org.example.project.features.dsfinvk.data.service.DsfinvkTransactionTseRows.tseVorgangsdatenFor
import org.example.project.features.dsfinvk.data.service.DsfinvkVatRows.parseVatRate
import org.example.project.features.dsfinvk.data.service.DsfinvkVatRows.roundVatTriple
import org.example.project.features.kassenbuch.domain.KassenbuchDatevText
import org.example.project.features.kassenbuch.domain.models.KassenbuchHeaderRecord
import org.example.project.features.zBon.domain.models.ZBonRecord
import org.example.project.utils.builder.tse.resolvedStartLogTimeSeconds
import org.example.project.utils.formatter.getTimeZone
import org.example.project.utils.formatter.toDecimalString
import java.math.BigDecimal
import java.math.RoundingMode

/**
 * The DSFinV-K rows of the fiscal Kassenbuch entries: Bonkopf, TSE, Bonpos, Bonkopf_USt and Z_GV_Typ.
 *
 * Split out of [DsfinvkExportServiceImpl]; the members are moved verbatim.
 */
internal object DsfinvkKassenbuchRows {
    // ============================================
    // Kassenbuch DSFinV-K Export Methods
    // ============================================

    /**
     * Generates transactions.csv row DTOs from Kassenbuch entries using BonkopfRowDto.
     *
     * Kassenbuch entries use BON_TYP = "AVSonstige" as they represent
     * non-sale transactions (cash movements, deposits, withdrawals, etc.).
     * BON_ID is namespaced via BonIdNamespace.kassenbuch to distinguish from regular bills.
     */
    internal fun generateKassenbuchTransactions(
        period: DsfinvkPeriod,
        kassenbuchEntries: List<DsfinvkKassenbuchEntry>,
        zBons: List<ZBonRecord>,
        cashRegisterId: String,
    ): List<DsfinvkExportDto.BonkopfRowDto> {
        return kassenbuchEntries.mapNotNull { entry ->
            // Membership: the entry's own closing if it is exported, else the covering window;
            // otherwise skip — never fabricate Z_NR=0 (audit H3). Shared with the businesscases
            // producer via kassenbuchClosingFor so the two agree exactly (round-3 INV-F8).
            val zBon =
                kassenbuchClosingFor(entry.header, zBons)
                    ?: return@mapNotNull null
            val employee = employeeOf(period, "Kassenbuch entry", entry.header.id, entry.header.employeeId)

            DsfinvkExportDto.BonkopfRowDto(
                zKasseId = cashRegisterId,
                zErstellung = formatDateTime(zBon.createdAt),
                zNr = zBon.zbonNummer,
                bonId = KassenbuchDsfinvkMapping.generateBonId(entry.header.id),
                bonNr = BonNrRanges.KASSENBUCH + entry.header.id,
                bonTyp = KassenbuchDsfinvkMapping.getBonTyp(entry.header.entryType),
                bonName = KassenbuchDsfinvkMapping.bonName(entry.header.entryType, counterpartyBookName(period, entry.header)),
                terminalId = null, // filled by DsfinvkTerminalAttribution from the signing ClientID (Anhang E p. 85)
                bonStorno = "0",
                bonStart = formatDateTime(entry.header.createdAt),
                bonEnde = formatDateTime(entry.header.createdAt),
                bedienerId = employee.employeeNumber,
                bedienerName = employeeDisplayName(employee),
                umsBrutto = entry.header.totalAmount.toDecimalString(), // Preserve sign: outgoing = negative
                kundeName = null,
                kundeId = null,
                kundeTyp = null,
                kundeStrasse = null,
                kundePlz = null,
                kundeOrt = null,
                kundeLand = null,
                kundeUstId = null,
                bonNotiz = entry.header.belegtext.take(255),
            )
        }
    }

    /** The name of [header]'s counterparty book, null when it has none; the period loads every entry's books. */
    private fun counterpartyBookName(
        period: DsfinvkPeriod,
        header: KassenbuchHeaderRecord,
    ): String? =
        header.counterpartyBookId?.let { id ->
            period.cashBooks[id]?.name
                ?: error("DSFinV-K export: counterparty book $id of Kassenbuch entry ${header.id} not loaded with the period")
        }

    /**
     * Generates transactions_tse.csv row DTOs from Kassenbuch entries with TSE data using TseTransaktionenRowDto.
     *
     * Emits a row for every entry, including unsigned/failed ones (TSE_TA_FEHLER populated,
     * signature fields empty) so transactions_tse.csv stays 1:1 with transactions.csv.
     */
    internal fun generateKassenbuchTransactionsTse(
        period: DsfinvkPeriod,
        kassenbuchEntries: List<DsfinvkKassenbuchEntry>,
        zBons: List<ZBonRecord>,
        cashRegisterId: String,
        tseIdBySerial: Map<String, Int>,
    ): List<DsfinvkExportDto.TseTransaktionenRowDto> {
        val lateSigning = period.lateSigningNotes[TseEntityType.KASSENBUCH].orEmpty()
        val pairs =
            kassenbuchEntries.mapNotNull { entry ->
                val tse = tseOf(period, "Kassenbuch entry", entry.header.id, entry.header.tseTransactionId)
                // Only a NORMAL-mode transaction is genuine Absicherung: simulation rows carry
                // fabricated pseudo-signatures, unsigned rows no device at all (STAM-4/5).
                val real = tse?.takeIf { it.tseMode == TseMode.NORMAL }
                val open = openTanrOf(period, TseEntityType.KASSENBUCH, entry.header.id.toString(), tse)

                val zBon =
                    kassenbuchClosingFor(entry.header, zBons)
                        ?: return@mapNotNull null

                entry.header.id.toString() to
                    DsfinvkExportDto.TseTransaktionenRowDto(
                        zKasseId = cashRegisterId,
                        zErstellung = formatDateTime(zBon.createdAt),
                        zNr = zBon.zbonNummer,
                        bonId = KassenbuchDsfinvkMapping.generateBonId(entry.header.id),
                        tseId = tseIdFor(real ?: open, tseIdBySerial),
                        tseTanr = real?.transactionNumber ?: open?.transactionNumber,
                        // TSE_TA_START: prefer the TSE hardware's own StartTransaction log time
                        // (tseStartTimestamp, populated from TransactionStartResultDto.timestamp in
                        // TseVorgangSigner — Task 17b) over the server
                        // clock (startTime), matching the TSE_TA_ENDE precedence below.
                        // M6: resolved by the SHARED chain the receipt QR uses, so one Vorgang cannot
                        // report two different start times on the two surfaces (Anhang I p. 123 and
                        // Anhang E p. 104 define the same value).
                        tseTaStart = (real ?: open)?.resolvedStartLogTimeSeconds()?.let { formatTseLogTime(it) },
                        // TSE_TA_ENDE: prefer the TSE hardware's own log time (tseTimestamp, populated from
                        // the finish/update/quickSign response) over the server clock (endTime) — DSFinV-K
                        // wants the TSE's own FinishTransaction log time, not when the server observed it.
                        tseTaEnde =
                            real?.tseTimestamp?.let { formatTseLogTime(it) }
                                ?: real?.endTime?.let { formatTseLogTime(it.toInstant(getTimeZone()).epochSeconds) },
                        tseTaVorgangsart = real?.processType,
                        tseTaSigz = real?.signatureCounter,
                        tseTaSig = real?.signature,
                        tseTaFehler = resolveTseTaFehler(tse, entry.header.tseSigningStatus, lateSigning[entry.header.id.toString()], open?.transactionNumber),
                        tseVorgangsdaten = tseVorgangsdatenFor(real),
                    )
            }

        return pairs.map { it.second } + supersededRowsFor(period, TseEntityType.KASSENBUCH, pairs.toMap(), tseIdBySerial)
    }

    /**
     * Generates lines.csv row DTOs from Kassenbuch entries using BonposRowDto.
     *
     * Each Kassenbuch entry can have multiple line items (for multi-VAT support).
     * Each line item creates a separate BonposRowDto with:
     * - GV_TYP based on entry type mapping
     * - Amount from line item vorzBetrag
     * - Line number for proper ordering
     */

    /**
     * The Kassenbuch entries that belong in a DSFinV-K package.
     *
     * Extracted rather than inlined at the call site so tests bind to the REAL predicate. A test
     * that re-declares this filter passes even after the rule is deleted from the export — on a
     * tax-office filing that is a guard which guards nothing.
     *
     * Two exclusions, dropped as a unit across all five kassenbuch consumers so no orphaned KB-
     * ids survive:
     *  - the Z-Bon aggregate entry, which double-counts revenue the bills already carry
     *    (spec 2026-07-09)
     *  - entries in a non-fiscal cash book (Tresor, Nebenkasse), which are not part of an
     *    elektronisches Aufzeichnungssystem, so §146a AO does not reach them
     *
     * With a single fiscal book the second clause drops nothing.
     */
    internal fun filterExportableKassenbuchEntries(entries: List<DsfinvkKassenbuchEntry>): List<DsfinvkKassenbuchEntry> =
        entries.filter { DsfinvkPeriodReader.isExportableKassenbuchEntry(it.header.isZbonAggregate, it.cashBook.isFiscal) }

    internal fun generateKassenbuchLineItems(
        kassenbuchEntries: List<DsfinvkKassenbuchEntry>,
        zBons: List<ZBonRecord>,
        cashRegisterId: String,
        /** BON_ID → the KB Bon's attributed TERMINAL_ID, set only when a terminal client signed it (Anhang E p. 93). */
        bonTerminalIds: Map<String, String> = emptyMap(),
    ): List<DsfinvkExportDto.BonposRowDto> {
        return kassenbuchEntries.flatMap { entry ->
            val zBon =
                kassenbuchClosingFor(entry.header, zBons)
                    ?: return@flatMap emptyList()

            // Create a row for each line item
            entry.lines.map { lineItem ->
                // True signed amount (cash-flow sign). The old abs()+header-direction
                // re-sign corrupted mixed-sign entries: every Z-Bon "Unbare Zahlung"
                // line exported positive. Uniform-sign entries are unchanged.
                val amount = lineItem.vorzBetrag
                val artikeltext = KassenbuchDatevText.effectiveBelegtext(entry.header, lineItem)
                val gvTyp =
                    KassenbuchDsfinvkMapping.getGvTyp(
                        entry.header.entryType,
                        lineItem.kind,
                        amount,
                        entry.corrected?.entryType,
                    )
                val gvName = KassenbuchDsfinvkMapping.getGvName(gvTyp)

                DsfinvkExportDto.BonposRowDto(
                    zKasseId = cashRegisterId,
                    zErstellung = formatDateTime(zBon.createdAt),
                    zNr = zBon.zbonNummer,
                    bonId = KassenbuchDsfinvkMapping.generateBonId(entry.header.id),
                    posZeile = lineItem.lineNumber.toString(),
                    gutscheinNr = null,
                    artikeltext = artikeltext,
                    posTerminalId = bonTerminalIds[KassenbuchDsfinvkMapping.generateBonId(entry.header.id)],
                    gvTyp = gvTyp,
                    gvName = gvName,
                    // Round-3 BPOS-4: a Kassenbuch cash movement is not an Inhaus/Außerhaus
                    // goods sale — render empty (Anhang G allows '').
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
                    stkBr = amount.toDecimalString(),
                )
            }
        }
    }

    /**
     * Aggregates Kassenbuch entries by GV_TYP for businesscases.csv using ZGvTypRowDto.
     *
     * Groups Kassenbuch entries by their mapped GV_TYP and calculates
     * aggregate totals for each business case type within each Z-Bon period.
     */
    internal fun aggregateKassenbuchBusinessCases(
        kassenbuchEntries: List<DsfinvkKassenbuchEntry>,
        zBons: List<ZBonRecord>,
        cashRegisterId: String,
    ): List<DsfinvkExportDto.ZGvTypRowDto> {
        val result = mutableListOf<DsfinvkExportDto.ZGvTypRowDto>()

        // Group entries by Z-Bon (or by date if no Z-Bon assigned)
        zBons.forEach { zBon ->
            val zBonId = zBon.id

            // Find Kassenbuch entries for this Z-Bon period. Round-3 INV-F8: use the SAME
            // single-closing resolution as generateKassenbuchTransactions — the old inline
            // `createdAt <= endTime` predicate double-counted an entry stamped exactly on a
            // shared closing boundary into both adjacent closings' businesscases.
            val entriesForZBon =
                kassenbuchEntries.filter { entry ->
                    kassenbuchClosingFor(entry.header, zBons)?.id == zBonId
                }

            // Aggregate by GV_TYP and UST_SCHLUESSEL
            data class AggregateKey(
                val gvTyp: String,
                val ustSchluessel: Int,
            )
            val aggregates = mutableMapOf<AggregateKey, KassenbuchBusinessCaseAggregate>()

            entriesForZBon.forEach { entry ->
                // Tz. 4 p. 31: only „Beleg" Vorgänge aggregate into the Kassenabschluss
                // (round-3 INV-F5). Legacy CLOSING_BALANCE snapshots are AVSonstige and must NOT
                // inflate the closing as a phantom Anfangsbestand; OPENING_BALANCE (now Beleg per
                // Anhang C p. 56) aggregates correctly as its genuine Anfangsbestand.
                if (KassenbuchDsfinvkMapping.getBonTyp(entry.header.entryType) !=
                    DsfinvkExportDto.ReceiptTypes.BELEG
                ) {
                    return@forEach
                }

                // Process each line item separately for proper VAT rate handling
                entry.lines.forEach { lineItem ->
                    val lineAmount = lineItem.vorzBetrag
                    val gvTyp =
                        KassenbuchDsfinvkMapping.getGvTyp(
                            entry.header.entryType,
                            lineItem.kind,
                            lineAmount,
                            entry.corrected?.entryType,
                        )

                    // True signed amount (cash-flow sign) — see generateKassenbuchLineItems.
                    val signedAmount = lineAmount

                    // Calculate VAT if applicable
                    val ustSchluessel: Int
                    val netAmount: BigDecimal
                    val vatAmount: BigDecimal

                    // Round-7 C1/C2: PER-LINE classification through the shared classifier (see
                    // generateAvLineVats). The MEHRZWECKGUTSCHEIN_EINLOESUNG special case that
                    // used to sit here is now redundant — the classifier pins that GV_TYP to the
                    // nicht-steuerbar class by spec (Anhang C p. 54 / V_2_3_02 Bsp. 2.2) — and the
                    // entry-level `hasVat` hoist is gone, so a CASH_WITHDRAWAL line no longer
                    // collapses to key 5 while its identical CASH_EXPENSE twin books key 1.
                    val vatRate =
                        KassenbuchTaxClassifier.effectiveVatRate(
                            gvTyp,
                            lineItem.ustSatz?.let { parseVatRate(it) },
                        )
                    if (vatRate.signum() == 0) {
                        // Nicht steuerbar (key 5) — brutto == netto, no USt. Reached both by a
                        // GV_TYP-pinned line and by a genuinely 0 %/rate-less one.
                        ustSchluessel = DsfinvkExportDto.VatKeyMapping.NICHT_STEUERBAR
                        netAmount = signedAmount
                        vatAmount = BigDecimal.ZERO
                    } else {
                        ustSchluessel = DsfinvkExportDto.VatKeyMapping.getVatKey(vatRate.toDouble())
                        // Net each KB line at scale 2 (was scale 4 + a later roundVatTriple re-round
                        // to 2 = DOUBLE rounding). This is the SAME round-3 INV-F6 fix applied to
                        // appendKassenbuchBonkopfUst (KB transactions_vat) and generateAvLineVats (KB
                        // lines_vat): all three KB producers now net each line once at scale 2, so
                        // Z_UMS_NETTO == BON_NETTO == Σ POS_NETTO for a KB entry's GV_TYP/key by
                        // construction. Brutto/gross and the aggregated set are unchanged.
                        netAmount = signedAmount.divide(BigDecimal.ONE + vatRate, 2, RoundingMode.HALF_UP)
                        vatAmount = signedAmount - netAmount
                    }

                    val key = AggregateKey(gvTyp, ustSchluessel)
                    val aggregate = aggregates.getOrPut(key) { KassenbuchBusinessCaseAggregate() }
                    aggregate.brutto += signedAmount
                    aggregate.netto += netAmount
                    aggregate.ust += vatAmount
                }
            }

            // Create result rows
            aggregates.forEach { (key, aggregate) ->
                if (aggregate.brutto != BigDecimal.ZERO) {
                    val (rBrutto, rNetto, rUst) = roundVatTriple(aggregate.brutto, aggregate.netto, aggregate.ust)
                    result.add(
                        DsfinvkExportDto.ZGvTypRowDto(
                            zKasseId = cashRegisterId,
                            zErstellung = formatDateTime(zBon.createdAt),
                            zNr = zBon.zbonNummer,
                            gvTyp = key.gvTyp,
                            gvName = KassenbuchDsfinvkMapping.getGvName(key.gvTyp),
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
     * Helper class for aggregating Kassenbuch business case amounts.
     */
    private class KassenbuchBusinessCaseAggregate {
        var brutto: BigDecimal = BigDecimal.ZERO
        var netto: BigDecimal = BigDecimal.ZERO
        var ust: BigDecimal = BigDecimal.ZERO
    }

    /**
     * transactions_vat rows for Beleg-typed Kassenbuch entries (audit H2): movement types
     * without VAT implication get the single key-5 decomposition row of their signed total
     * (Anhang C: Geldtransit/Privateinlage/-entnahme „ohne USt-Bezug (ID 5)"); Umsatz-family
     * entries decompose per line, netting each line ONCE at scale 2 — the SAME scale-2
     * per-line netting used by [aggregateKassenbuchBusinessCases] (Z_UMS_NETTO) and
     * [generateAvLineVats]' KB rows (Σ POS_NETTO), so all three KB producers agree to the cent
     * for a given BON_ID/UST_SCHLUESSEL (round-3 INV-F6). Aggregated per UST_SCHLUESSEL here.
     *
     * Round-4 INV-1: the per-line GV_TYP is resolved through the SAME
     * [KassenbuchDsfinvkMapping.getGvTyp] call the other two producers use, so a
     * MehrzweckgutscheinEinloesung line is bucketed to key 5 / USt 0 here too.
     *
     * Round-7 C1/C2/E3: „movement types without VAT implication" is no longer an ENTRY-level
     * decision at all. The admissible UST_SCHLUESSEL is a property of the LINE's GV_TYP, so every
     * line is classified individually via [KassenbuchTaxClassifier] — the SAME classifier the TSE
     * `Kassenbeleg-V1` builder and the other two CSV VAT producers use. The old entry-level
     * `hasVatImplication` boolean could not represent Anhang I p. 118's entry (one Vorgang mixing a
     * container-5 voucher line with 19 % and 7 % Umsatz lines) and had drifted from the signed TSE
     * payload in BOTH directions — the exporter booked `CASH_WITHDRAWAL` at key 5 although its
     * GV_TYP is the same `Auszahlung` as `CASH_EXPENSE`, while the builder booked the nine
     * spec-pinned key-5 GV_TYPs at their declared rate.
     */
    internal fun appendKassenbuchBonkopfUst(
        kassenbuchEntries: List<DsfinvkKassenbuchEntry>,
        zBons: List<ZBonRecord>,
        cashRegisterId: String,
        result: MutableList<DsfinvkExportDto.BonkopfUstRowDto>,
    ) {
        class VatAcc {
            var brutto: BigDecimal = BigDecimal.ZERO
            var netto: BigDecimal = BigDecimal.ZERO
            var ust: BigDecimal = BigDecimal.ZERO
        }
        kassenbuchEntries
            .filter { KassenbuchDsfinvkMapping.getBonTyp(it.header.entryType) == DsfinvkExportDto.ReceiptTypes.BELEG }
            .forEach { entry ->
                val zBon =
                    kassenbuchClosingFor(entry.header, zBons)
                        ?: return@forEach
                val perKey = mutableMapOf<Int, VatAcc>()
                entry.lines.forEach { lineItem ->
                    val amount = lineItem.vorzBetrag
                    // Per-line GV_TYP via the SAME call the other two KB VAT producers use
                    // ([generateAvLineVats], [aggregateKassenbuchBusinessCases]). getGvTyp
                    // returns the header GV_TYP unchanged for non-Umsatz-family entries, so a
                    // GUTSCHEIN line inside e.g. a CASH_EXPENSE keeps its declared rate and is
                    // NOT re-bucketed (pinned by DsfinvkKassenbuchPerLineGvTypTest).
                    val lineGvTyp =
                        KassenbuchDsfinvkMapping.getGvTyp(
                            entry.header.entryType,
                            lineItem.kind,
                            amount,
                            entry.corrected?.entryType,
                        )
                    // Round-7 C1/C2/E3: the admissible key is a property of the LINE's GV_TYP, so
                    // classification is per-line through the shared classifier. This block used to
                    // be gated by an ENTRY-LEVEL `hasVatImplication` boolean hoisted above the
                    // loop, with a whole-entry else-branch that booked Σ lines at key 5 — a shape
                    // that structurally cannot express Anhang I p. 118's entry (a container-5
                    // MehrzweckgutscheinEinloesung line alongside 19 % and 7 % Umsatz lines) and
                    // needed a hand-written MEHRZWECKGUTSCHEIN_EINLOESUNG patch, now redundant.
                    // The else-branch accumulated `entry.totalAmount`, which the repository
                    // computes as Σ line vorzBetrag, so the per-line sum below is identical for
                    // every entry that used to take it.
                    val rate =
                        KassenbuchTaxClassifier.effectiveVatRate(
                            lineGvTyp,
                            lineItem.ustSatz?.let { parseVatRate(it) },
                        )
                    val (key, net, vat) =
                        if (rate.signum() == 0) {
                            Triple(DsfinvkExportDto.VatKeyMapping.NICHT_STEUERBAR, amount, BigDecimal.ZERO)
                        } else {
                            // Net each line at scale 2 (was scale 4 + a later roundVatTriple re-round
                            // to 2 = DOUBLE rounding) so BON_NETTO/BON_UST match Σ lines_vat
                            // POS_NETTO/POS_UST for this BON_ID/key EXACTLY — generateAvLineVats' KB
                            // rows net each line at scale 2 (round(amount/(1+rate), 2)), so summing
                            // per-line scale-2 nets here reproduces that sum by construction
                            // (round-3 INV-F6, mirrors applyLineVatGroupResidual's single-netting
                            // principle: one net per amount at the emitted scale, no re-round).
                            val net = amount.divide(BigDecimal.ONE + rate, 2, RoundingMode.HALF_UP)
                            Triple(DsfinvkExportDto.VatKeyMapping.getVatKey(rate.toDouble()), net, amount - net)
                        }
                    val acc = perKey.getOrPut(key) { VatAcc() }
                    acc.brutto += amount
                    acc.netto += net
                    acc.ust += vat
                }
                perKey.forEach { (key, acc) ->
                    val (rBrutto, rNetto, rUst) = roundVatTriple(acc.brutto, acc.netto, acc.ust)
                    result.add(
                        DsfinvkExportDto.BonkopfUstRowDto(
                            zKasseId = cashRegisterId,
                            zErstellung = formatDateTime(zBon.createdAt),
                            zNr = zBon.zbonNummer,
                            bonId = KassenbuchDsfinvkMapping.generateBonId(entry.header.id),
                            ustSchluessel = key,
                            bonBrutto = rBrutto.toDecimalString(),
                            bonNetto = rNetto.toDecimalString(),
                            bonUst = rUst.toDecimalString(),
                        ),
                    )
                }
            }
    }
}
