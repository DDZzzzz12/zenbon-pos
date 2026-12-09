package org.example.project.features.dsfinvk.data.service

import org.example.project.core.domain.dto.dsfinvk.DsfinvkExportDto
import org.example.project.core.domain.enums.kassenbuch.CorrectionRole
import org.example.project.export.dsfinvk.builder.KassenbuchDsfinvkMapping
import org.example.project.features.bill.domain.models.BillRecord
import org.example.project.features.bill.mapper.RebilledOriginals
import org.example.project.features.dsfinvk.data.service.DsfinvkBonIds.bonIdForBill
import org.example.project.features.dsfinvk.data.service.DsfinvkBonIds.bonIdForCancellationBatch
import org.example.project.features.dsfinvk.data.service.DsfinvkBonIds.bonIdForOrder
import org.example.project.features.dsfinvk.data.service.DsfinvkBonIds.cancellationBatchKey
import org.example.project.features.dsfinvk.data.service.DsfinvkExportErrors.fileGenerationFailed
import org.example.project.features.dsfinvk.data.service.DsfinvkFormatting.formatDateTime
import org.example.project.features.dsfinvk.data.service.DsfinvkPeriodLookups.billOf
import org.example.project.features.dsfinvk.data.service.DsfinvkPeriodLookups.cancellationClosingFor
import org.example.project.features.dsfinvk.data.service.DsfinvkPeriodLookups.closingFor
import org.example.project.features.dsfinvk.data.service.DsfinvkPeriodLookups.kassenbuchClosingFor
import org.example.project.features.dsfinvk.data.service.DsfinvkPeriodLookups.orderClosingFor
import org.example.project.features.dsfinvk.data.service.DsfinvkPeriodLookups.originalOf
import org.example.project.features.dsfinvk.data.service.DsfinvkPeriodLookups.sessionOf
import org.example.project.features.zBon.domain.models.ZBonRecord

/**
 * The DSFinV-K `references.csv` and `allocation_groups.csv` rows.
 *
 * Split out of [DsfinvkExportServiceImpl]; the members are moved verbatim.
 */
internal object DsfinvkReferenceRows {
    // ============================================
    // DSFinV-K Phase 1 & 2 New CSV Generation Methods
    // ============================================

    /**
     * Generates allocation_groups.csv row DTOs from bills.
     *
     * Maps each bill to its allocation group (table session) for proper
     * revenue attribution. Required by DSFinV-K for table-based operations.
     */
    internal fun generateAllocationGroups(
        period: DsfinvkPeriod,
        bills: List<DsfinvkBill>,
        zBons: List<ZBonRecord>,
        cashRegisterId: String,
        orders: List<DsfinvkOrder> = emptyList(),
        cancellations: List<DsfinvkCancellation> = emptyList(),
    ): List<DsfinvkExportDto.AllocationGroupRowDto> {
        val zBonMap = zBons.associateBy { it.id }
        val result = mutableListOf<DsfinvkExportDto.AllocationGroupRowDto>()

        bills.forEach { (bill) ->
            val zBon = zBonMap[bill.zbonId]
            val session = sessionOf(period, "bill", bill.id, bill.tableSessionId)

            result.add(
                DsfinvkExportDto.AllocationGroupRowDto(
                    zKasseId = cashRegisterId,
                    zErstellung = zBon?.let { formatDateTime(it.createdAt) } ?: "",
                    zNr = zBon?.zbonNummer ?: 0L,
                    bonId = bonIdForBill(bill.id),
                    // Tz. 2.7.1 / GoBD Rz. 94: ABRECHNUNGSKREIS must UNIQUELY identify the Geschäftsvorfall — a bare table number repeats per visit and across the same closing; the session id disambiguates (round-3 BKOPF-2).
                    abrechnungskreis = "Tisch-${session.tableNumber}/S-${session.id}",
                ),
            )
        }

        // Add allocation groups for orders (table number links orders to eventual bills)
        orders.forEach { (order) ->
            val zBon = orderClosingFor(order, zBons) ?: return@forEach
            val session = sessionOf(period, "order", order.id, order.tableSessionId)

            result.add(
                DsfinvkExportDto.AllocationGroupRowDto(
                    zKasseId = cashRegisterId,
                    zErstellung = formatDateTime(zBon.createdAt),
                    zNr = zBon.zbonNummer,
                    bonId = bonIdForOrder(order.id),
                    abrechnungskreis = "Tisch-${session.tableNumber}/S-${session.id}",
                ),
            )
        }

        // Add allocation groups for cancellations
        cancellations.forEach { row ->
            val (cancellation, item) = row
            val zBon = cancellationClosingFor(cancellation, zBons) ?: return@forEach
            val session = sessionOf(period, "order line", item.id, item.sessionId)

            result.add(
                DsfinvkExportDto.AllocationGroupRowDto(
                    zKasseId = cashRegisterId,
                    zErstellung = formatDateTime(zBon.createdAt),
                    zNr = zBon.zbonNummer,
                    bonId = bonIdForCancellationBatch(cancellationBatchKey(row)),
                    abrechnungskreis = "Tisch-${session.tableNumber}/S-${session.id}",
                ),
            )
        }

        return result
    }

    /**
     * Header-level `references.csv` row from [bill] to the [original] Vorgang it reverses (a Storno),
     * replaces (a Zahlartwechsel Neubuchung) or re-bills (a sale settling items a "re-open the table"
     * Storno handed back). [zBon] is [bill]'s own closing; the REFERENCED closing is read off
     * [original] itself, so an original in an earlier closing resolves to that closing.
     */
    private fun billHeaderReference(
        period: DsfinvkPeriod,
        bill: BillRecord,
        zBon: ZBonRecord?,
        original: BillRecord,
        cashRegisterId: String,
    ): DsfinvkExportDto.ReferenceRowDto {
        // REFERENCED closing read DIRECTLY off the original bill — the export-range
        // map lost it for cross-period stornos (audit BKOPF-6).
        val refZBon = billClosingOf(period, original)
        return DsfinvkExportDto.ReferenceRowDto(
            zKasseId = cashRegisterId,
            zErstellung = zBon?.let { formatDateTime(it.createdAt) } ?: "",
            zNr = zBon?.zbonNummer ?: 0L,
            bonId = bonIdForBill(bill.id),
            posZeile = null, // Header-level reference
            refTyp = DsfinvkExportDto.ReferenceTypes.TRANSAKTION,
            // REF_NAME qualifies only „ExterneSonstige" (Anhang E p. 102).
            refName = null,
            // REF_DATUM = „Zeitstempel des Kassenabschlusses, auf den referenziert
            // wird", full ISO 8601 — not a date-only of the bill's own end time.
            refDatum =
                refZBon?.let { formatDateTime(it.createdAt) }
                    ?: formatDateTime(original.endTime),
            refZKasseId = cashRegisterId,
            refZNr = refZBon?.zbonNummer,
            refBonId = bonIdForBill(original.id),
        )
    }

    /**
     * The closing [bill] is linked to, from [period], which loads the closing of every bill it holds (an original in an
     * earlier closing included); null for a bill linked to none.
     */
    private fun billClosingOf(
        period: DsfinvkPeriod,
        bill: BillRecord,
    ): ZBonRecord? =
        bill.zbonId?.let { id ->
            period.zBonsById[id] ?: error("DSFinV-K export: closing $id of bill ${bill.id} not loaded with the period")
        }

    /**
     * Generates references.csv row DTOs from bills.
     *
     * Creates reference entries for:
     * - Storno bills referencing their original (cancelled) bill
     * - Zahlartwechsel Neubuchungen referencing the stornoed original they replace
     * - Re-bills: a sale settling items a "re-open the table" Storno handed back references each
     *   stornoed original those items came from ([RebilledOriginals], merged with a Neubuchung's own
     *   link so an original is referenced once)
     * - Item-level cancellations referencing original order items
     * - Kassenbuch correction REVERSALs referencing the entry they reverse (round-4 BKOPF-1)
     */
    internal fun generateReferences(
        period: DsfinvkPeriod,
        bills: List<DsfinvkBill>,
        zBons: List<ZBonRecord>,
        cashRegisterId: String,
        kassenbuchEntries: List<DsfinvkKassenbuchEntry> = emptyList(),
        cancellations: List<DsfinvkCancellation> = emptyList(),
    ): List<DsfinvkExportDto.ReferenceRowDto> {
        // Every closing a loaded Vorgang names, for the closing a corrected Kassenbuch original is linked to.
        val closingsById = period.zBonsById
        val zBonMap = zBons.associateBy { it.id }
        val result = mutableListOf<DsfinvkExportDto.ReferenceRowDto>()

        // M3: the reversing Vorgang must name what it reverses — Anhang B p. 45 („eine Referenz auf
        // den ursprünglichen Vorgang muss erfolgen") and Tz. 4.2.2.
        //
        // `cancellations` was never passed here at all. The only cancellation branch lived inside
        // the bills loop below, reachable only for a BILLED item holding a cancellation — which the
        // service forbids, since only OPEN items can be cancelled and an OPEN item has no bill. So
        // every Storno Vorgang went out with nothing saying which Bestellung it reverses.
        //
        // The referenced Vorgang is the ORDER: the items were cancelled while OPEN, so they were
        // never billed. One row per cancel action, matching the one Vorgang it exports as (M2).
        cancellations.groupBy(::cancellationBatchKey).forEach { (batchKey, batch) ->
            val first = batch.minBy { it.cancellation.id }
            val cancellationZBon = cancellationClosingFor(first.cancellation, zBons) ?: return@forEach
            // An order-less line (attached straight to the session) has no original Vorgang to
            // point at; emitting a dangling REF_BON_ID would be worse than emitting nothing.
            val order = first.order ?: return@forEach
            // The referenced closing is resolved the same way generateOrderTransactions resolves it
            // (the order's own closing, else its window for an unlinked legacy order).
            val orderZBon = orderClosingFor(order, zBons)

            result.add(
                DsfinvkExportDto.ReferenceRowDto(
                    zKasseId = cashRegisterId,
                    zErstellung = formatDateTime(cancellationZBon.createdAt),
                    zNr = cancellationZBon.zbonNummer,
                    bonId = bonIdForCancellationBatch(batchKey),
                    // Header-level: the reference is to the whole reversed Vorgang, not one line.
                    posZeile = null,
                    refTyp = DsfinvkExportDto.ReferenceTypes.TRANSAKTION,
                    // REF_NAME qualifies only „ExterneSonstige" (Anhang E p. 102).
                    refName = null,
                    // REF_DATUM = „Zeitstempel des Kassenabschlusses, auf den referenziert wird".
                    refDatum =
                        orderZBon?.let { formatDateTime(it.createdAt) }
                            ?: formatDateTime(order.orderTime),
                    refZKasseId = cashRegisterId,
                    refZNr = orderZBon?.zbonNummer,
                    refBonId = bonIdForOrder(order.id),
                ),
            )
        }

        bills.forEach { (bill) ->
            val zBon = zBonMap[bill.zbonId]
            val deletedBill = bill.deletedBillId?.let { originalOf(period, bill) }
            val rebooksBill = bill.rebooksBillId?.let { billOf(period, "Neubuchung original", bill.id, it) }
            // Shared with the item-level pass below. On a Storno these are the ORIGINAL's items
            // (sourceItemsOf), which is why re-bill derivation skips Stornos.
            val orderItems = period.itemsByBill[deletedBill?.id ?: bill.id].orEmpty()

            // Header-level reference: Storno bill referencing original
            if (deletedBill != null) {
                result.add(billHeaderReference(period, bill, zBon, original = deletedBill, cashRegisterId))
            } else {
                // Neubuchung after a Zahlartwechsel names the stornoed original it replaces, and a sale
                // settling handed-back items names every original they came from (Anhang E, REF_TYP
                // «Transaktion»; Anhang B p. 45). One distinct set: a Neubuchung's copies carry its own
                // original too, which must still be referenced once. The Storno carries its own row.
                val originals =
                    RebilledOriginals.of(
                        rebooksId = rebooksBill?.id,
                        itemSourceIds = orderItems.map { it.duplicatedFromBillId },
                    )
                // The period follows every item source to its bill; an id it did not find names no
                // bill at all, which base skipped too.
                originals.forEach { originalId ->
                    val original = if (originalId == rebooksBill?.id) rebooksBill else period.billsById[originalId]
                    if (original != null) result.add(billHeaderReference(period, bill, zBon, original = original, cashRegisterId))
                }
            }
            if (deletedBill == null && rebooksBill == null && bill.clearsSalesInvoiceId != null) {
                // 4c-2c: a till clearing references the Vorgang that opened the receivable — the
                // ORIGINAL bill (§Anhang B p. 45, „eine Referenz auf den ursprünglichen Vorgang").
                // The period asked the accounting port for exactly these bills and loaded each
                // original; an original id that names no bill is skipped, as base skipped it.
                val originalBill = period.clearingOriginals[bill.id]?.let { period.billsById[it] }
                if (originalBill != null) {
                    val refZBon = billClosingOf(period, originalBill)
                    result.add(
                        DsfinvkExportDto.ReferenceRowDto(
                            zKasseId = cashRegisterId,
                            zErstellung = zBon?.let { formatDateTime(it.createdAt) } ?: "",
                            zNr = zBon?.zbonNummer ?: 0L,
                            bonId = bonIdForBill(bill.id),
                            posZeile = null, // Header-level reference
                            refTyp = DsfinvkExportDto.ReferenceTypes.TRANSAKTION,
                            refName = null,
                            refDatum =
                                refZBon?.let { formatDateTime(it.createdAt) }
                                    ?: formatDateTime(originalBill.endTime),
                            refZKasseId = cashRegisterId,
                            refZNr = refZBon?.zbonNummer,
                            refBonId = bonIdForBill(originalBill.id),
                        ),
                    )
                }
            }

            // Item-level references: Cancelled order items (the item's single cancellation, as
            // base's back-reference resolved it; an item with several has none).
            orderItems.forEach { item ->
                val cancellation = period.cancellationsByItem[item.id]
                if (cancellation != null) {
                    // This row belongs to the ORIGINAL bill's Bonkopf (bonId/zNr above are the
                    // bill's own), but must REFERENCE the Cancellation's own independent
                    // transaction — a Cancellation is a full standalone BON_ID (BON_TYP
                    // "AVBestellung"/"AVTraining", its own TSE signing; see
                    // generateCancellationTransactions) with its own Z-Bon assignment
                    // (cancellation.zBon), which can differ from the original bill's Z-Bon/period.
                    // Previously refBonId repeated bonIdForBill(bill.id.value) — a redundant
                    // self-link to the SAME row's own bonId — instead of pointing at the
                    // cancellation Vorgang it is meant to reference (RA-4). refZNr is likewise
                    // corrected to the cancellation's own Z-Bon number, mirroring the header-level
                    // storno reference above (which sources refZNr from the REFERENCED bill's own
                    // zBon, not the referencing row's).
                    // Direction per Anhang E p. 103: the REFERENCING row lives on the
                    // REVERSING Vorgang (the Cancellation), REF_BON_ID is „die ursprüngliche
                    // BON_ID" — the ordered line's bill. Round-3 BKOPF-3/BPOS-1: POS_ZEILE here is
                    // „Zeilennummer des referenzierenden Vorgangs" (index.xml line 1598) — the
                    // Cancellation's OWN single line ("1", see generateCancellationLineItems), NOT
                    // the original line's number. Round-3 CONT-4: resolve the cancellation's
                    // closing with the SAME membership pattern as generateCancellationTransactions
                    // (own closing, else covering window, else SKIP) — never a fabricated Z_NR=0.
                    val cancellationZBon =
                        cancellationClosingFor(cancellation, zBons)
                            ?: return@forEach
                    result.add(
                        DsfinvkExportDto.ReferenceRowDto(
                            zKasseId = cashRegisterId,
                            zErstellung = formatDateTime(cancellationZBon.createdAt),
                            zNr = cancellationZBon.zbonNummer,
                            bonId = bonIdForCancellationBatch(cancellationBatchKey(cancellation)),
                            posZeile = "1",
                            refTyp = DsfinvkExportDto.ReferenceTypes.TRANSAKTION,
                            refName = null,
                            refDatum =
                                zBon?.let { formatDateTime(it.createdAt) }
                                    ?: formatDateTime(cancellation.createdAt),
                            refZKasseId = cashRegisterId,
                            refZNr = zBon?.zbonNummer,
                            refBonId = bonIdForBill(bill.id),
                        ),
                    )
                }
            }
        }

        // Round-4 BKOPF-1: a Kassenbuch correction REVERSAL is a „negative Darstellung eines
        // Beleges" (KassenbuchServiceImpl.correctEntry books CORRECTION_OUT/CORRECTION_IN with the
        // original's amounts sign-inverted, BON_TYP Beleg, linked by `correctsHeaderId`). Tz. 4.2.2
        // p. 35 for exactly that form: „muss ein Datensatz in der Datei: Bon_Referenzen angelegt
        // werden", repeated for the umgekehrte-Vorzeichen Beleg generally in Anhang B p. 45. This
        // producer only ever saw `bills`, so the equivalent bill storno WAS referenced while the
        // Kassenbuch counter-booking was untraceable to the Vorgang it reverses.
        kassenbuchEntries.forEach { entry ->
            // ONLY the REVERSAL. The RE_ENTRY carries the same `correctsHeaderId` link but is a
            // genuine new Geschäftsvorfall — referencing the original from it would assert a
            // Stornierung that the re-booking does not perform.
            if (entry.header.correctionRole != CorrectionRole.REVERSAL) return@forEach
            val original = entry.corrected ?: return@forEach

            // The REFERENCING row lives in the reversal's own Kassenabschluss. Same membership rule
            // as every other Kassenbuch producer (kassenbuchClosingFor) so the reference cannot
            // claim a closing the header rows were never emitted under; skip rather than fabricate
            // Z_NR=0 (audit H3).
            val zBon = kassenbuchClosingFor(entry.header, zBons) ?: return@forEach

            // REF_* describe the REFERENCED closing, which is frequently NOT the reversal's: a
            // correction booked today against an entry from a closing three days ago must carry
            // that closing's Z_NR and Zeitstempel. Read the link DIRECTLY off the original entity
            // (mirroring the bill-storno branch above, audit BKOPF-6) so it stays correct even when
            // the referenced closing lies outside `zBons`; only an UNLINKED legacy original falls
            // back to window attribution.
            val refZBon =
                original.zBonId?.let { linked ->
                    // The period loads the closing of every corrected original, so a miss is a
                    // closing taken after the period was read: refuse with the rows named rather
                    // than fall back to the window, which would change REF_Z_NR.
                    closingsById[linked]
                        ?: error(
                            "Kassenbuch reversal ${entry.header.id}: closing $linked of original " +
                                "${original.id} not loaded with the period",
                        )
                } ?: closingFor(zBons, original.createdAt)

            // m9: Anhang E p. 102 — REF_Z_NR/REF_DATUM „ist nur bei REF_TYP «Transaktion» zu füllen",
            // and here the referent IS a Transaktion. If neither the direct link nor window
            // attribution can name the referenced closing (an unlinked legacy original whose closing
            // is not in the exported set), emitting the row would leave REF_Z_NR blank — a
            // non-conformant reference. Fail loud with the entry to fix, the same fail-on-bad-master-
            // data stance as the country (STAM-6) and serial (m13) guards, rather than ship a
            // references.csv an importer silently mis-joins.
            if (refZBon == null) {
                throw fileGenerationFailed(
                    "Kassenbuch reversal ${entry.header.id} references original ${original.id}, " +
                        "whose Kassenabschluss cannot be resolved (no zbon link and no closing covers " +
                        "its date) — REF_Z_NR would be blank on a REF_TYP «Transaktion» row " +
                        "(Anhang E p. 102). Link the original entry to its closing and re-export.",
                )
            }

            result.add(
                DsfinvkExportDto.ReferenceRowDto(
                    zKasseId = cashRegisterId,
                    zErstellung = formatDateTime(zBon.createdAt),
                    zNr = zBon.zbonNummer,
                    bonId = KassenbuchDsfinvkMapping.generateBonId(entry.header.id),
                    // POS_ZEILE is „Zeilennummer des referenzierenden Vorgangs" (index.xml line
                    // 1598) — omitted for a Bonkopf-level reference. Putting the REFERENCED entry's
                    // line number here would produce a dangling (BON_ID, POS_ZEILE) join.
                    posZeile = null,
                    refTyp = DsfinvkExportDto.ReferenceTypes.TRANSAKTION,
                    // REF_NAME qualifies only „ExterneSonstige" (Anhang E p. 102).
                    refName = null,
                    // REF_DATUM = „Zeitstempel des Kassenabschlusses, auf den referenziert wird",
                    // full ISO 8601 — the referenced closing's own timestamp (refZBon is guaranteed
                    // non-null by the m9 guard above), never the reversal's and never a fallback to
                    // the entry's own createdAt.
                    refDatum = formatDateTime(refZBon.createdAt),
                    refZKasseId = cashRegisterId,
                    refZNr = refZBon.zbonNummer,
                    refBonId = KassenbuchDsfinvkMapping.generateBonId(original.id),
                ),
            )
        }

        return result
    }
}
