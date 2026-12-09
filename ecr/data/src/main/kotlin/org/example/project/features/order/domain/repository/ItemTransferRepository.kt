package org.example.project.features.order.domain.repository

import kotlinx.datetime.LocalDateTime
import org.example.project.features.order.domain.models.ItemTransferRecord
import java.util.UUID

/**
 * Item-transfer data access. The reads go over a [org.example.project.db.DatabaseEngine] and return
 * [ItemTransferRecord]s; [insert] writes on the same engine. Never opens a transaction (the calling service owns it).
 */
interface ItemTransferRepository {
    /** The transfers into or out of session [sessionId], by `transfer_time`, then id. */
    fun bySession(sessionId: Long): List<ItemTransferRecord>

    /** The transfers in [start]..[end] (both inclusive), by `transfer_time`, then id. */
    fun between(
        start: LocalDateTime,
        end: LocalDateTime,
    ): List<ItemTransferRecord>

    /**
     * Records one transfer event of [itemIds] from session [fromSessionId] to session [toSessionId] by employee
     * [employeeId], stamped now: `order_item_ids` holds the ids in the given order, `order_item_id` stays NULL.
     * Returns the new row's id.
     *
     * @throws IllegalArgumentException when [itemIds] is empty
     */
    fun insert(
        itemIds: List<Long>,
        fromSessionId: Long,
        toSessionId: Long,
        employeeId: UUID,
        reason: String?,
    ): Long
}
