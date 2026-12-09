package org.example.project.features.order.domain.repository

import kotlinx.datetime.LocalDateTime
import org.example.project.core.domain.enums.tse.TseSigningStatus
import org.example.project.features.order.domain.models.CancellationRecord
import org.example.project.features.order.domain.models.NewCancellation

/**
 * Cancellation data access over a [org.example.project.db.DatabaseEngine]: [createdBetween] returns
 * [CancellationRecord]s; the writes ([insertBatch], [recordSigning], [setSigningStatus], [deleteBatch]) address the
 * rows of one cancel call by their batch id, [recordSigningOfLegacyItems] by their order items. Never opens a
 * transaction (the calling service owns it).
 */
interface CancellationRepository {
    /**
     * The cancellations created in [start]..[end] (both inclusive), by `created_at`, then id; training rows
     * only when [includeTraining].
     */
    fun createdBetween(
        start: LocalDateTime,
        end: LocalDateTime,
        includeTraining: Boolean = false,
    ): List<CancellationRecord>

    /** Inserts [rows] in list order, created now, PENDING and linked to no TSE transaction; an empty [rows] runs no query. */
    fun insertBatch(rows: List<NewCancellation>)

    /**
     * Stamps every row of batch [batchId] with the signing [status] and links it to TSE transaction
     * [tseTransactionId]; a null id leaves the link as it is. Returns how many rows changed.
     */
    fun recordSigning(
        batchId: String,
        tseTransactionId: Long?,
        status: TseSigningStatus,
    ): Int

    /** Stamps every row of batch [batchId] with the signing [status], the link left as it is. Returns how many rows changed. */
    fun setSigningStatus(
        batchId: String,
        status: TseSigningStatus,
    ): Int

    /**
     * The signing outcome of a TSE queue row written before the batch id existed: its reference is the legacy shape
     * `id;id;…`, the order item ids of one cancel call. Stamps, for each item of [orderItemIds], its cancellation
     * with the lowest id with [status] and links it to TSE transaction [tseTransactionId]; a null id leaves the link
     * as it is. An item's later cancellations are left untouched; repeated ids count once. Returns how many rows
     * changed.
     */
    fun recordSigningOfLegacyItems(
        orderItemIds: List<Long>,
        tseTransactionId: Long?,
        status: TseSigningStatus,
    ): Int

    /** Deletes every row of batch [batchId]; returns how many. */
    fun deleteBatch(batchId: String): Int

    /** The cancellations in no Z-Bon yet, training rows included, created strictly after [start]; by id. */
    fun unclosedCreatedAfter(start: LocalDateTime): List<CancellationRecord>

    /**
     * The cancellations the closings [zBonIds] took in (`zbon_id IN`), training rows included, by id; any number of
     * ids (the read is chunked), an empty collection runs no query.
     */
    fun byZBons(zBonIds: Collection<Long>): List<CancellationRecord>

    /**
     * The cancellation of each of [orderItemIds] that has exactly one, keyed by order item id. An item with several
     * cancellations has no key, as the entity back-reference (`OrderItem.cancellation`, a `singleOrNull`) resolves it;
     * an item with none has no key either. Any number of ids (the read is chunked); an empty collection runs no query.
     */
    fun byOrderItemIds(orderItemIds: Collection<Long>): Map<Long, CancellationRecord>

    /** Sets `zbon_id` of exactly the cancellations [ids] to [zBonId] and nothing else; returns the rows changed (repeated ids count once). */
    fun stampZBon(
        ids: Collection<Long>,
        zBonId: Long,
    ): Int
}
