package org.example.project.features.dsfinvk.data.service

import kotlinx.datetime.LocalDateTime
import kotlinx.datetime.toInstant
import org.example.project.core.domain.dto.dsfinvk.DsfinvkExportDto
import org.example.project.core.domain.dto.tse.TseSigningNoteDto
import org.example.project.core.domain.enums.setup.TseMode
import org.example.project.core.domain.enums.tse.TseEntityType
import org.example.project.core.domain.enums.tse.TseSigningStatus
import org.example.project.core.utils.lateSigningReasonLabelDe
import org.example.project.features.bill.domain.models.BillRecord
import org.example.project.features.dsfinvk.data.service.DsfinvkBonIds.bonIdForBill
import org.example.project.features.dsfinvk.data.service.DsfinvkBonIds.bonIdForCancellationBatch
import org.example.project.features.dsfinvk.data.service.DsfinvkBonIds.bonIdForOrder
import org.example.project.features.dsfinvk.data.service.DsfinvkBonIds.cancellationBatchKey
import org.example.project.features.dsfinvk.data.service.DsfinvkFormatting.formatDateTime
import org.example.project.features.dsfinvk.data.service.DsfinvkFormatting.formatTseLogTime
import org.example.project.features.dsfinvk.data.service.DsfinvkPeriodLookups.cancellationClosingFor
import org.example.project.features.dsfinvk.data.service.DsfinvkPeriodLookups.cancellationTseOf
import org.example.project.features.dsfinvk.data.service.DsfinvkPeriodLookups.orderClosingFor
import org.example.project.features.dsfinvk.data.service.DsfinvkPeriodLookups.tseOf
import org.example.project.features.dsfinvk.data.service.DsfinvkStammdatenRows.tseIdFor
import org.example.project.features.dsfinvk.data.service.DsfinvkStammdatenRows.tseSerialKey
import org.example.project.features.tse.domain.models.TseTransactionRecord
import org.example.project.features.zBon.domain.models.ZBonRecord
import org.example.project.utils.builder.tse.resolvedStartLogTimeSeconds
import org.example.project.utils.formatter.getTimeZone
import java.time.format.DateTimeFormatter

/** DSFinV-K 2.4, TSE_Transaktionen: TSE_TA_FEHLER is at most 200 characters. */
private const val TSE_TA_FEHLER_MAX_LENGTH = 200

/**
 * The DSFinV-K `transactions_tse.csv` rows of bills, orders and cancellations, their TSE_TA_FEHLER and superseded rows.
 *
 * Split out of [DsfinvkExportServiceImpl]; the members are moved verbatim.
 */
internal object DsfinvkTransactionTseRows {
    /**
     * m7: TSE_VORGANGSDATEN — the signed processData, for the subset that can be emitted faithfully.
     *
     * Anhang E p. 105 makes this optional („Optional können hier die Daten des Vorgangs
     * (processData) … dargestellt werden. Dies erleichtert die Fehlersuche für die … Finanz-
     * verwaltung") and forbids surrounding spaces („Vorgehende und/oder nachfolgende Leerzeichen
     * sind nicht zulässig"). The field was hardcoded null on a FALSE premise — that pos-tse does
     * not surface the payload — but `processDataHash` holds exactly the signed processData (the QR
     * reads it back too).
     *
     * Only NORMAL-mode rows: a simulation payload is not genuine Absicherung, and an unsigned row
     * has none. Trimmed per the space rule.
     *
     * A payload containing CR/LF (a Bestellung-V1 row-separated by „\r") is OMITTED, not emitted:
     * `escapeString` collapses CR/LF to a space (CONT-7), which would produce a payload that no
     * longer verifies against the signature while looking like it should. An honestly-absent
     * optional field beats a silently-corrupted one. Kassenbeleg-V1 and SonstigerVorgang payloads
     * use `^`/`_`/`:` separators with no CR/LF, so the fiscally-central receipts are covered.
     */
    internal fun tseVorgangsdatenFor(real: TseTransactionRecord?): String? {
        val payload = real?.processDataHash?.trim()?.takeIf { it.isNotEmpty() } ?: return null
        if (payload.any { it == '\r' || it == '\n' }) return null
        return payload
    }

    /**
     * Generates transactions_tse.csv row DTOs from bills with TSE data using TseTransaktionenRowDto.
     *
     * DSFinV-K/§146a AO requires every fiscally-relevant Beleg in transactions.csv to have a
     * matching transactions_tse.csv row — even when the TSE was unavailable at signing time.
     * Bills with `tseTransaction == null` (e.g. committed under TseFailureBehavior.FAIL) still
     * get a row here, with the signature fields empty and TSE_TA_FEHLER documenting the outage.
     */
    internal fun generateTransactionsTse(
        period: DsfinvkPeriod,
        bills: List<BillRecord>,
        zBons: List<ZBonRecord>,
        cashRegisterId: String,
        tseIdBySerial: Map<String, Int>,
    ): List<DsfinvkExportDto.TseTransaktionenRowDto> {
        val zBonMap = zBons.associateBy { it.id }
        val lateSigning = period.lateSigningNotes[TseEntityType.BILL].orEmpty()

        // Bill and row are paired INSIDE the map, like the three other producers: a later filter
        // over either list would silently misalign a zip, attributing one Bon's superseded TANR to
        // another Bon.
        val pairs =
            bills.map { bill ->
                val tse = tseOf(period, "bill", bill.id, bill.tseTransactionId)
                // Only a NORMAL-mode transaction is genuine Absicherung: simulation rows carry
                // fabricated pseudo-signatures, unsigned rows no device at all (STAM-4/5).
                val real = tse?.takeIf { it.tseMode == TseMode.NORMAL }
                val open = openTanrOf(period, TseEntityType.BILL, bill.id.toString(), tse)
                val zBon = zBonMap[bill.zbonId]

                bill.id.toString() to
                    DsfinvkExportDto.TseTransaktionenRowDto(
                        zKasseId = cashRegisterId,
                        zErstellung = zBon?.let { formatDateTime(it.createdAt) } ?: "",
                        zNr = zBon?.zbonNummer ?: 0L,
                        bonId = bonIdForBill(bill.id),
                        tseId = tseIdFor(real ?: open, tseIdBySerial),
                        tseTanr = real?.transactionNumber ?: open?.transactionNumber,
                        // TSE_TA_START: prefer the TSE hardware's own StartTransaction log time
                        // (tseStartTimestamp, populated from TransactionStartResultDto.timestamp in
                        // TseVorgangSigner — Task 17b) over the server
                        // clock (startTime), matching the TSE_TA_ENDE precedence below.
                        // startTime is shop-local wall time written via currentTimeStamp(); reinterpreting it as UTC shifted the instant by the UTC offset while claiming Z (round-3 STAM-2/TSER-10). Convert with the write zone.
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
                        tseTaFehler = resolveTseTaFehler(tse, bill.tseSigningStatus, lateSigning[bill.id.toString()], open?.transactionNumber),
                        tseVorgangsdaten = tseVorgangsdatenFor(real),
                    )
            }

        return pairs.map { it.second } +
            supersededRowsFor(period, TseEntityType.BILL, pairs.toMap(), tseIdBySerial)
    }

    /**
     * Resolves the TSE_TA_FEHLER value for a transactions_tse.csv row.
     *
     * Returns `null` only when the transaction was genuinely signed by the TSE (`tse != null`).
     * Otherwise returns a status-appropriate German description so an unsigned Beleg never
     * appears in transactions_tse.csv without an explanation (§146a AO documented-outage
     * requirement). The wording distinguishes a genuine outage (FAILED) from a still-pending
     * late-signing state (QUEUED/PENDING/PROCESSING), which is NOT an "Ausfall".
     */

    /**
     * `TSE_TA_FEHLER` — DSFinV-K 2.4: "Freies Feld für Erläuterungen von Problemen in der
     * Kommunikation zwischen Aufzeichnungssystem und TSE", at most 200 characters.
     *
     * [note] is the Vorgang's Nachsignierung record (tse_late_signing). With one, the field names
     * the outage's cause and start — and, once the Vorgang is signed late, keeps saying so: a
     * late signature is valid, but the outage behind it must stay documented (AEAO zu § 146a
     * Nr. 1.14.1: "Ausfallzeiten und -grund einer TSE sind zu dokumentieren"). Without a record the
     * texts are unchanged, and a Vorgang signed on time still leaves the field empty.
     */
    internal fun resolveTseTaFehler(
        tse: TseTransactionRecord?,
        signingStatus: TseSigningStatus,
        note: TseSigningNoteDto? = null,
        openTanr: Long? = null,
    ): String? {
        // A SIMULATION-mode transaction is not genuine Absicherung — its fabricated
        // pseudo-signature is suppressed by the producers and the row documented here (STAM-5).
        if (tse != null && tse.tseMode == TseMode.SIMULATION) return "TSE-Simulationsmodus"
        if (tse != null && tse.tseMode == TseMode.NORMAL) {
            val signedAt = note?.signedAt ?: return null
            return taFehler("Nachsigniert am ${taFehlerDateTime(signedAt)}", note)
        }
        if (tse != null) return "TSE deaktiviert"
        return when (signingStatus) {
            TseSigningStatus.FAILED -> taFehler(withOpenTanr("TSE-Ausfall: Signierung fehlgeschlagen", openTanr), note)
            TseSigningStatus.QUEUED,
            TseSigningStatus.PENDING,
            TseSigningStatus.PROCESSING,
            -> taFehler(withOpenTanr("TSE-Signierung ausstehend (Nachsignierung)", openTanr), note)
            TseSigningStatus.CANCELLED -> taFehler(withOpenTanr("TSE-Signierung abgebrochen", openTanr), note)
            TseSigningStatus.DISABLED -> "TSE deaktiviert"
            TseSigningStatus.SIMULATION -> "TSE-Simulationsmodus"
            // SIGNED without a TseTransaction should not occur; emit a diagnostic fallback.
            TseSigningStatus.SIGNED -> "TSE-Transaktion fehlt"
            // Deliberately a throw, NOT a diagnostic string like the SIGNED case above — the two
            // are different kinds of "shouldn't happen". A SIGNED row with no TseTransaction is a
            // description gap on a row that legitimately belongs in the export. NOT_APPLICABLE is
            // written on a NON-FISCAL cash book (Tresor) entry and on the fiscal Z-Bon aggregate; the
            // aggregate is removed by the `!isZbonAggregate` filter before this point, so reaching
            // here means safe cash (or the aggregate) is being written into a tax-office export: a
            // scope violation. Aborting the
            // export is strictly better than describing it, because the fiscal filter in
            // `generateExport` is what should have excluded this row.
            TseSigningStatus.NOT_APPLICABLE ->
                error("Non-fiscal cash-book entry reached DSFinV-K export — the fiscal filter is broken")
        }
    }

    /**
     * [head], then the TANR the device opened for the unsigned Vorgang and never finished (follow-up 6(b)), ahead of the
     * Nachsignierung note so the 200-character cut never drops it.
     */
    private fun withOpenTanr(
        head: String,
        openTanr: Long?,
    ): String = if (openTanr == null) head else "$head, TSE-Transaktion $openTanr gestartet, nicht abgeschlossen"

    /**
     * The STARTED row of the [kind] Vorgang [referenceId] when it has no linked transaction ([tse] is null): the TANR
     * opened for it on the device and never finished. Its `transactions_tse.csv` row then names that TSE, TANR and start,
     * so the TANR in the TSE export has a DSFinV-K counterpart; the signature fields stay empty (follow-up 6(b)).
     */
    internal fun openTanrOf(
        period: DsfinvkPeriod,
        kind: TseEntityType,
        referenceId: String,
        tse: TseTransactionRecord?,
    ): TseTransactionRecord? = if (tse != null) null else period.openStartedByReference[kind]?.get(referenceId)

    /**
     * [head], then — when the Vorgang has a Nachsignierung record — the outage's cause and start and
     * the recorded failure, e.g. "Nachsigniert am 19.09.2026 18:23:49 – TSE nicht erreichbar seit
     * 19.09.2026 18:23:49 (TSE_UNREACHABLE: …)". Cut to the field's 200 characters.
     */
    private fun taFehler(
        head: String,
        note: TseSigningNoteDto?,
    ): String {
        val text =
            if (note == null) {
                head
            } else {
                "$head – ${lateSigningReasonLabelDe(note.reasonCode)} seit ${taFehlerDateTime(note.queuedAt)} (${note.reasonText})"
            }
        return text.take(TSE_TA_FEHLER_MAX_LENGTH)
    }

    /** ISO local date-time as stored → `dd.MM.yyyy HH:mm:ss`; unparseable text is kept as is. */
    private fun taFehlerDateTime(isoLocal: String): String =
        runCatching {
            java.time.LocalDateTime
                .parse(isoLocal)
                .format(DateTimeFormatter.ofPattern("dd.MM.yyyy HH:mm:ss"))
        }.getOrDefault(isoLocal)

    /**
     * The SUPERSEDED transactions belonging to the exported Vorgänge, deduplicated.
     *
     * The union of the period's two routes, because neither alone is complete: [DsfinvkPeriod.supersededByReference]
     * (by the exported Vorgänge' reference ids, cancellations by their batch key, which also catches a superseded row
     * whose replacement link was never written) and [DsfinvkPeriod.supersededLinked] (by `superseded_by_id`). The
     * reader builds both from the same reference sets the producers emit.
     */
    internal fun supersededTransactionsForExport(period: DsfinvkPeriod): List<TseTransactionRecord> =
        (period.supersededLinked + period.supersededByReference.values.flatten()).distinctBy { it.id }

    /**
     * Extra TSE_Transaktionen rows for SUPERSEDED TANRs (design 2026-09-22 D2, §4.6): the device
     * closed the TANR without the till receiving its finish, and the Vorgang was signed again under
     * a new TANR (TR-03153-1 §9.4). The old TANR is listed on the SAME Bon with empty signature
     * fields and "ersetzt" in TSE_TA_FEHLER, so every TANR in the TSE export has a DSFinV-K row. It
     * is never exported as an AVBelegabbruch Vorgang: the Bon was paid.
     *
     * The rows are the period's superseded rows of [entityType] by reference, in TANR order.
     */
    internal fun supersededRowsFor(
        period: DsfinvkPeriod,
        entityType: TseEntityType,
        rowsByReference: Map<String, DsfinvkExportDto.TseTransaktionenRowDto>,
        tseIdBySerial: Map<String, Int>,
    ): List<DsfinvkExportDto.TseTransaktionenRowDto> {
        if (rowsByReference.isEmpty()) return emptyList()
        return period.supersededByReference[entityType]
            .orEmpty()
            .mapNotNull { tx ->
                val base = rowsByReference[tx.referenceId] ?: return@mapNotNull null
                val replacementTanr = tx.supersededById?.let { period.tseTransactions[it]?.transactionNumber }
                base.copy(
                    tseId = tseIdBySerial[tseSerialKey(tx)],
                    tseTanr = tx.transactionNumber,
                    tseTaStart = tx.tseStartTimestamp?.let { formatTseLogTime(it) },
                    tseTaEnde = null,
                    tseTaVorgangsart = null,
                    tseTaSigz = null,
                    tseTaSig = null,
                    tseTaFehler = supersededTaFehler(tx.transactionNumber, replacementTanr),
                    tseVorgangsdaten = null,
                )
            }
    }

    /**
     * A neutral text, true for every cause a TANR is superseded for (follow-up 6(a)): the device closing it without
     * the till receiving the finish, an unidentified or other attached TSE, a foreign answer, a switch to SIMULATION
     * (then there is no replacement TANR). The cause itself is in the `tse_explanation` register and the
     * `TSE_TRANSACTION_SUPERSEDED` audit row.
     */
    private fun supersededTaFehler(
        tanr: Long?,
        replacementTanr: Long?,
    ): String =
        (
            "TSE-Transaktion $tanr ersetzt" +
                (replacementTanr?.let { " durch TANR $it" } ?: "")
        ).take(TSE_TA_FEHLER_MAX_LENGTH)

    /**
     * Generates transactions_tse.csv row DTOs from Orders with TSE data.
     *
     * Emits a row for every order, including unsigned/failed ones (TSE_TA_FEHLER populated,
     * signature fields empty) so transactions_tse.csv stays 1:1 with transactions.csv.
     */
    internal fun generateOrderTransactionsTse(
        period: DsfinvkPeriod,
        orders: List<DsfinvkOrder>,
        zBons: List<ZBonRecord>,
        cashRegisterId: String,
        tseIdBySerial: Map<String, Int>,
    ): List<DsfinvkExportDto.TseTransaktionenRowDto> {
        val lateSigning = period.lateSigningNotes[TseEntityType.ORDER].orEmpty()
        val pairs =
            orders.mapNotNull { (order) ->
                val tse = tseOf(period, "order", order.id, order.tseTransactionId)
                // Only a NORMAL-mode transaction is genuine Absicherung: simulation rows carry
                // fabricated pseudo-signatures, unsigned rows no device at all (STAM-4/5).
                val real = tse?.takeIf { it.tseMode == TseMode.NORMAL }
                val open = openTanrOf(period, TseEntityType.ORDER, order.id.toString(), tse)

                val zBon = orderClosingFor(order, zBons) ?: return@mapNotNull null

                order.id.toString() to
                    DsfinvkExportDto.TseTransaktionenRowDto(
                        zKasseId = cashRegisterId,
                        zErstellung = formatDateTime(zBon.createdAt),
                        zNr = zBon.zbonNummer,
                        bonId = bonIdForOrder(order.id),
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
                        tseTaFehler = resolveTseTaFehler(tse, order.tseSigningStatus, lateSigning[order.id.toString()], open?.transactionNumber),
                        tseVorgangsdaten = tseVorgangsdatenFor(real),
                    )
            }

        return pairs.map { it.second } + supersededRowsFor(period, TseEntityType.ORDER, pairs.toMap(), tseIdBySerial)
    }

    /**
     * Generates transactions_tse.csv row DTOs from Cancellations with TSE data.
     *
     * Emits a row for every cancellation, including unsigned/failed ones (TSE_TA_FEHLER
     * populated, signature fields empty) so transactions_tse.csv stays 1:1 with transactions.csv.
     */
    internal fun generateCancellationTransactionsTse(
        period: DsfinvkPeriod,
        cancellations: List<DsfinvkCancellation>,
        zBons: List<ZBonRecord>,
        cashRegisterId: String,
        tseIdBySerial: Map<String, Int>,
    ): List<DsfinvkExportDto.TseTransaktionenRowDto> {
        // M2: ONE row per Vorgang, so transactions_tse stays 1:1 with transactions.csv. The batch
        // shares a single TSE transaction (one signature over one payload covering all its lines),
        // which is exactly what makes that signature verifiable against this Beleg.
        // The queue keys a cancellation Vorgang by its batch id — the same key as the grouping here.
        val lateSigning = period.lateSigningNotes[TseEntityType.CANCELLATION].orEmpty()
        val pairs =
            cancellations.groupBy(::cancellationBatchKey).mapNotNull { (batchKey, batch) ->
                val cancellation = batch.minBy { it.cancellation.id }.cancellation
                val tse = cancellationTseOf(period, cancellation)
                // Only a NORMAL-mode transaction is genuine Absicherung: simulation rows carry
                // fabricated pseudo-signatures, unsigned rows no device at all (STAM-4/5).
                val real = tse?.takeIf { it.tseMode == TseMode.NORMAL }
                val open = openTanrOf(period, TseEntityType.CANCELLATION, batchKey, tse)

                val zBon = cancellationClosingFor(cancellation, zBons) ?: return@mapNotNull null

                batchKey to
                    DsfinvkExportDto.TseTransaktionenRowDto(
                        zKasseId = cashRegisterId,
                        zErstellung = formatDateTime(zBon.createdAt),
                        zNr = zBon.zbonNummer,
                        bonId = bonIdForCancellationBatch(batchKey),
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
                        tseTaFehler = resolveTseTaFehler(tse, cancellation.tseSigningStatus, lateSigning[batchKey], open?.transactionNumber),
                        tseVorgangsdaten = tseVorgangsdatenFor(real),
                    )
            }

        return pairs.map { it.second } + supersededRowsFor(period, TseEntityType.CANCELLATION, pairs.toMap(), tseIdBySerial)
    }
}
