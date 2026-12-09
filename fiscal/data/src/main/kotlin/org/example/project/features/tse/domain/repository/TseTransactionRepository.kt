package org.example.project.features.tse.domain.repository

import org.example.project.features.tse.domain.models.NewTseTransaction
import org.example.project.features.tse.domain.models.TseTransactionRecord
import org.example.project.features.tse.domain.models.TseTransactionResult

/**
 * The `tse_transaction` rows the signer writes and reads. Every member runs on the caller's transaction and never
 * opens one (the signer wraps each step in its own short `Transactor.run`).
 *
 * Per `pos-server/CLAUDE.md`: repositories never return Result and never throw `PosException`; a database error
 * reaches the caller as the driver's exception.
 *
 * Upgraded installs may carry a non-unique `tse_transaction_one_live_per_vorgang`, so nothing here relies on at
 * most one live row per Vorgang: [findCurrentByReference] picks the newest.
 */
interface TseTransactionRepository : TseTransactionReader {
    /**
     * Inserts [new] and returns the stored row. The serial is stored as hex (TR-03153-1 §9.3.2) in both serial
     * columns; a SIMULATION row keeps `tse_serial_hex` null, as it names no device.
     */
    fun insert(new: NewTseTransaction): TseTransactionRecord

    /** The Vorgang's current TSE transaction: the newest row of ([referenceId], [entityType]) that is not SUPERSEDED. */
    fun findCurrentByReference(
        referenceId: String,
        entityType: String,
    ): TseTransactionRecord?

    /**
     * A signed row written before entity_type existed (E1), matched by reference AND process type AND the exact
     * process data, so it is the same Vorgang by construction. The process type is part of the match because one
     * reference id can carry two Vorgänge of different kinds, and identical payloads across kinds are conceivable.
     * Oldest id first, so the adopted row is stable across calls.
     */
    fun findLegacySigned(
        referenceId: String,
        processType: String,
        processData: String,
    ): TseTransactionRecord?

    /** Marks [id] SUPERSEDED; false when no such row exists. */
    fun markSuperseded(id: Long): Boolean

    /** Points the SUPERSEDED row [id] at its replacement. */
    fun linkReplacement(
        id: Long,
        replacementId: Long,
    )

    /**
     * Writes a device answer onto [id]: every non-null field of [result] replaces the stored value, a null one keeps
     * it. Returns the stored row, or null when no row [id] exists.
     */
    fun recordResult(
        id: Long,
        result: TseTransactionResult,
    ): TseTransactionRecord?

    /** Completed rows (an end time is set), paged in id order. */
    fun findCompleted(
        limit: Int,
        offset: Int,
    ): List<TseTransactionRecord>

    /** The SUPERSEDED rows whose replacement (`superseded_by_id`) is one of [ids], in id order. */
    fun supersededLinkedTo(ids: Collection<Long>): List<TseTransactionRecord>

    /**
     * The SUPERSEDED rows of the Vorgänge [referenceIds] whose entity type is one of [entityTypes], by
     * `transaction_number` (a row without one first) then id. This also finds a superseded row whose replacement link
     * was never written.
     */
    fun supersededByReference(
        entityTypes: Collection<String>,
        referenceIds: Collection<String>,
    ): List<TseTransactionRecord>

    /**
     * The NORMAL-mode STARTED rows of the Vorgänge [referenceIds] whose entity type is one of [entityTypes]: TANRs opened
     * on the device and never finished. Same order as [supersededByReference].
     */
    fun startedByReference(
        entityTypes: Collection<String>,
        referenceIds: Collection<String>,
    ): List<TseTransactionRecord>
}
