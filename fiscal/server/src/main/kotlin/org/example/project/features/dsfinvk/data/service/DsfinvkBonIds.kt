package org.example.project.features.dsfinvk.data.service

import org.example.project.export.dsfinvk.builder.BonIdNamespace
import org.example.project.features.order.domain.models.CancellationRecord

/**
 * The namespaced BON_IDs, the BON_NR ranges and the cancellation batch keys of the DSFinV-K export.
 *
 * Split out of [DsfinvkExportServiceImpl]; the members are moved verbatim.
 */
internal object DsfinvkBonIds {
    /**
     * BON_NR ranges for Vorgänge without a printed Beleg number. Anhang E p. 84 defines BON_NR
     * as the register-assigned number that „entspricht der auf dem Bon gedruckten Nummer" —
     * bills therefore export their printed number ([bonNrForBill]); AV Vorgänge (orders,
     * cancellations, Kassenbuch entries) print none and get deterministic per-type ranges that
     * cannot collide with printed bill numbers. Documented in manual/dsfinvk-export.html.
     */
    internal object BonNrRanges {
        const val BILL_FALLBACK = 800_000_000L
        const val ORDER = 900_000_000L
        const val CANCELLATION = 920_000_000L
        const val KASSENBUCH = 940_000_000L
    }

    // ============================================
    // BON_ID namespacing (DSFinV-K audit finding C5)
    // ============================================
    //
    // Bills, Orders and Cancellations are three separate LongIdTables, each with its own
    // auto-increment sequence starting at 1 — so Bill#1, Order#1 and Cancellation#1 would all
    // emit BON_ID="1" and collide in transactions.csv, making every parent/child join (lines,
    // lines_vat, datapayment, transactions_tse, itemamounts, subitems, allocation_groups,
    // references) ambiguous. To keep BON_IDs globally unique within an export, every source
    // gets a stable namespace prefix — the prefix strings for all four sources (bill/order/
    // cancellation/kassenbuch) are defined in one place, BonIdNamespace. The SAME helper MUST be
    // used for a source's parent header AND all its child producers (and any references pointing
    // at it) so children still join to exactly one parent.

    // The prefix STRINGS live only in BonIdNamespace; these thin delegates keep the call sites
    // terse and read the same as the existing KassenbuchDsfinvkMapping.generateBonId convention.

    /** Namespaced BON_ID for a Bill (transactions.csv Beleg + all its child rows). */
    internal fun bonIdForBill(billId: Long): String = BonIdNamespace.bill(billId)

    /** Namespaced BON_ID for an Order (AVBestellung header + its child rows). */
    internal fun bonIdForOrder(orderId: Long): String = BonIdNamespace.order(orderId)

    /** Namespaced BON_ID for a Cancellation (Storno header + its child rows). */

    /**
     * Groups the `Cancellation` rows created by ONE cancel action (M2).
     *
     * The rows are per-item, but the action is one Vorgang covered by one TSE signature — the same
     * shape an order of N items already has. Falls back for rows written before `batchId` existed:
     * their shared `tseTransaction` was the de-facto batch key, and an unsigned legacy row can only
     * stand alone.
     */
    internal fun cancellationBatchKey(cancellation: CancellationRecord): String =
        // Legacy rows sharing a transaction WERE one action — grouping them changes their BON_ID
        // from N separate C-<id> to one C-tx<n>. That is the point: their old shape was the
        // unverifiable one. DSFinV-K requires BON_ID uniqueness within a closing, not stability
        // across re-exports. A legacy row with no batch and no signature was already a standalone
        // one-line Vorgang, so it keeps exactly the BON_ID it always had. The one rule lives with
        // the period reader, which keys the late-signing notes and superseded rows by it.
        DsfinvkPeriodReader.cancellationBatchKey(
            batchId = cancellation.batchId,
            tseTransactionId = cancellation.tseTransactionId,
            id = cancellation.id,
        )

    /** [cancellationBatchKey] of one of the export's own cancellations. */
    internal fun cancellationBatchKey(cancellation: DsfinvkCancellation): String = cancellationBatchKey(cancellation.cancellation)

    internal fun bonIdForCancellationBatch(batchKey: String): String = BonIdNamespace.cancellation(batchKey)
}
