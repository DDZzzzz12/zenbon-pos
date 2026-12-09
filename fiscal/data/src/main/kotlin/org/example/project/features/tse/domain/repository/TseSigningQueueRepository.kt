/**
 * Data access to `tse_signing_queue`, the Vorgänge waiting for a (re)try against the TSE.
 *
 * Plain data access: never returns Result, never throws `PosException`, and never opens a transaction — every member
 * runs on the caller's (`Transactor.run`). Lookups return `T?`; create and the marks return the stored record, null
 * when there is no such entry.
 *
 * @since 1.0.0
 * @author Generated with Claude Code
 */
package org.example.project.features.tse.domain.repository

import kotlinx.datetime.LocalDateTime
import org.example.project.core.domain.enums.tse.TseEntityType
import org.example.project.core.domain.enums.tse.TseSigningStatus
import org.example.project.features.tse.domain.models.NewTseSigningQueueEntry
import org.example.project.features.tse.domain.models.TseSigningQueueRecord

interface TseSigningQueueRepository {
    companion object {
        /**
         * How long a PROCESSING entry is considered leased by the worker that claimed it.
         *
         * PROCESSING is committed BEFORE the device is called, so a kill during signing would
         * otherwise strand a fiscal Vorgang forever: `TseSigningStatus.PROCESSING.canRetry()` is
         * false and nothing ever moves it to FAILED — unsigned, never retried, no alarm. Treating
         * the status as a LEASE instead makes the entry claimable again once it expires, and the
         * signer's STARTED-row adoption makes the resumed attempt safe: it FINISHES the same
         * transaction number rather than signing the payload a second time.
         *
         * The value must exceed the longest plausible device call (including the driver's own
         * timeouts and a restart of the connection) so a worker that is merely slow is never raced
         * by a second one; the Swissbit driver's operations are bounded in seconds, so fifteen
         * minutes is generous by two orders of magnitude while still bounding how long an
         * interrupted Vorgang stays invisible.
         *
         * The claim is NOT atomic: the select and the `markAsProcessing` are separate statements
         * with no `SELECT … FOR UPDATE`, so two workers can both claim the same entry — the lease
         * narrows that window, it does not close it. What actually prevents a double signature is
         * the partial unique index `tse_transaction_one_live_per_vorgang` (V82), which fails the
         * loser's first commit. That index is PostgreSQL-only, so this safety rests on running
         * PostgreSQL, which production does; a deployment whose index had to be created non-unique
         * (see the migration) is protected only by the application-level checks until its
         * duplicates are resolved.
         */
        const val PROCESSING_LEASE_MINUTES = 15L
    }

    /** Stores [new] PENDING, retry 0 of 10, created now; returns the stored record. */
    fun create(new: NewTseSigningQueueEntry): TseSigningQueueRecord

    /** Retrieves a queue entry by its ID, or null if not found. */
    fun findById(id: Long): TseSigningQueueRecord?

    /**
     * The queue entry of Vorgang ([referenceId], [entityType]), or null. After a terminal entry a Vorgang can hold
     * several; the newest (highest id) still open one is returned (PENDING, PROCESSING, QUEUED, or FAILED, which an
     * operator may retry), else the newest of all (SIGNED or CANCELLED).
     */
    fun findByReference(
        referenceId: String,
        entityType: TseEntityType,
    ): TseSigningQueueRecord?

    /**
     * The entry of Vorgang ([referenceId], [entityType]) still being worked on (PENDING, PROCESSING or QUEUED), the
     * newest if there are several, or null. Unlike [findByReference], a newer FAILED entry does not hide it.
     */
    fun findActiveByReference(
        referenceId: String,
        entityType: TseEntityType,
    ): TseSigningQueueRecord?

    /**
     * True if ANY queue row already references this entity, regardless of status (incl. terminal
     * SIGNED/FAILED/CANCELLED). Existence of any row means the worker path already owns this
     * Vorgang, so the PENDING-sweeper (TSER-9) must not double-enqueue it.
     */
    fun existsForReference(
        referenceId: String,
        entityType: TseEntityType,
    ): Boolean

    /**
     * Retrieves queue entries ready for processing: PENDING/QUEUED whose retry time has come, plus
     * PROCESSING entries whose lease has expired (see [PROCESSING_LEASE_MINUTES]), oldest first
     * (`created_at`, then id).
     *
     * [ignoreBackoff] also takes PENDING/QUEUED entries whose retry time has not come yet — what an
     * operator's "retry now" means once they have removed the cause (E2E round 4, R4-8). An
     * unexpired PROCESSING lease is never taken either way: that entry is on the device right now.
     */
    fun findReadyForProcessing(
        limit: Int = 50,
        ignoreBackoff: Boolean = false,
    ): List<TseSigningQueueRecord>

    /** The oldest entry still waiting to be signed (PENDING or QUEUED), or null when none waits. */
    fun findOldestAwaitingSigning(): TseSigningQueueRecord?

    /** Queue entries in [status], newest first (ties by id, descending). */
    fun findByStatus(
        status: TseSigningStatus,
        limit: Int = 100,
        offset: Int = 0,
    ): List<TseSigningQueueRecord>

    /** Queue entries of [entityType], newest first (ties by id, descending). */
    fun findByEntityType(
        entityType: TseEntityType,
        limit: Int = 100,
        offset: Int = 0,
    ): List<TseSigningQueueRecord>

    /**
     * Sets the status; a null [error] or [errorCode] keeps the stored one. Writes only those columns, never the retry
     * count or the transaction link. Returns null if not found.
     */
    fun updateStatus(
        id: Long,
        status: TseSigningStatus,
        error: String? = null,
        errorCode: String? = null,
    ): TseSigningQueueRecord?

    /** Marks a queue entry as processing (in progress), its attempt stamped now. Returns null if not found. */
    fun markAsProcessing(id: Long): TseSigningQueueRecord?

    /** Marks a queue entry as signed now by [tseTransactionId], its error cleared. Returns null if not found. */
    fun markAsSigned(
        id: Long,
        tseTransactionId: Long,
    ): TseSigningQueueRecord?

    /** Marks a queue entry for retry (QUEUED, one more retry counted in SQL). Returns null if not found. */
    fun markForRetry(
        id: Long,
        error: String,
        errorCode: String? = null,
        nextRetryAt: LocalDateTime,
    ): TseSigningQueueRecord?

    /**
     * Marks a queue entry for retry after an attempt that never reached the device (QUEUED, the retry count
     * unchanged, the error and [nextRetryAt] written). Returns null if not found.
     */
    fun markForRetryUncounted(
        id: Long,
        error: String,
        errorCode: String? = null,
        nextRetryAt: LocalDateTime,
    ): TseSigningQueueRecord?

    /**
     * Marks a queue entry as permanently failed, its last attempt counted (the retry count includes it, so an entry
     * that failed its 10th attempt shows 10 of 10). Returns null if not found.
     */
    fun markAsFailed(
        id: Long,
        error: String,
        errorCode: String? = null,
    ): TseSigningQueueRecord?

    /**
     * For an operator's retry: when entry [id] has used up its counted attempts (retry count at or above the maximum),
     * raises the maximum to one past the count, so exactly one more counted attempt is allowed and the count stays the
     * number of attempts made. True when the maximum was raised, false when attempts were left or there is no entry.
     */
    fun allowOneMoreAttempt(id: Long): Boolean

    /** Cancels a queue entry. Returns null if not found. */
    fun cancel(id: Long): TseSigningQueueRecord?

    /** The number of entries in every status, zero for a status no entry has. */
    fun getStatusCounts(): Map<TseSigningStatus, Long>

    /**
     * Deletes the entries created before [olderThan] in one of [statuses]; returns how many. The default is the settled
     * statuses only: SIGNED and CANCELLED (an abandonment is recorded in the late-signing and audit tables). A FAILED
     * entry is a Vorgang that never got its signature and is kept until an operator retries or abandons it (rt77).
     */
    fun deleteOldEntries(
        olderThan: LocalDateTime,
        statuses: List<TseSigningStatus> =
            listOf(
                TseSigningStatus.SIGNED,
                TseSigningStatus.CANCELLED,
            ),
    ): Int
}
