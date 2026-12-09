package org.example.project.features.order.domain.repository

import org.example.project.core.domain.enums.order.ItemStatus
import org.example.project.features.order.domain.models.ItemExtraRecord
import org.example.project.features.order.domain.models.NewItemExtra
import org.example.project.features.order.domain.models.NewOrderItem
import org.example.project.features.order.domain.models.OrderItemRecord

/**
 * Order-line data access. The reads go over a [org.example.project.db.DatabaseEngine] and return
 * [OrderItemRecord]s (product and VAT joined) and [ItemExtraRecord]s; the writes ([insert], [insertExtras],
 * [moveToSession], [moveOrdersToSession], [cancelOpen], [setStatus]) run on the same engine. Never opens a transaction (the calling service owns
 * it).
 */
interface OrderItemRepository {
    fun findById(id: Long): OrderItemRecord?

    /** The lines among [ids] that exist, by id; an empty [ids] runs no query, a long one is read in chunks of 500. */
    fun findByIds(ids: Collection<Long>): List<OrderItemRecord>

    /** The lines of session [sessionId], by id; only those in [status] unless it is null. */
    fun bySession(
        sessionId: Long,
        status: ItemStatus?,
    ): List<OrderItemRecord>

    /** How many lines sit on session [sessionId], whatever their status. */
    fun countBySession(sessionId: Long): Long

    /**
     * The lines placed on the orders among [orderIds], by id, whichever session they are on now (a line moved to
     * another table keeps its order). An empty [orderIds] runs no query.
     */
    fun byOrders(orderIds: Collection<Long>): List<OrderItemRecord>

    /** The lines billed on the bills among [billIds] (`bill_id`), by id. An empty [billIds] runs no query. */
    fun byBills(billIds: Collection<Long>): List<OrderItemRecord>

    /**
     * Per bill among [billIds], the distinct `duplicated_from_bill_id` values of its lines, null for a line no Storno
     * handed back, in no particular order; a bill without lines has no entry. An empty [billIds] runs no query.
     */
    fun billSources(billIds: Collection<Long>): Map<Long, List<Long?>>

    /**
     * The options captured on [itemIds], grouped by line and by id within a line; a line without options has no
     * entry. An empty [itemIds] runs no query.
     */
    fun extrasOf(itemIds: Collection<Long>): Map<Long, List<ItemExtraRecord>>

    /**
     * Moves the lines among [ids] to session [sessionId]; when [transferred] it also marks them transferred, otherwise
     * their flag stays as it is. Returns how many lines changed; an empty [ids] runs no query.
     */
    fun moveToSession(
        ids: Collection<Long>,
        sessionId: Long,
        transferred: Boolean,
    ): Int

    /** Moves the orders among [orderIds] to session [sessionId]; returns how many changed. An empty [orderIds] runs no query. */
    fun moveOrdersToSession(
        orderIds: Collection<Long>,
        sessionId: Long,
    ): Int

    /**
     * Sets the lines among [ids] that are still OPEN to CANCELLED and returns how many changed; a line in any other
     * status is left as it is. The caller compares the count with the lines it meant to cancel, so the guard holds
     * on every engine whatever its isolation level. An empty [ids] runs no query.
     */
    fun cancelOpen(ids: Collection<Long>): Int

    /** Sets the status of the lines among [ids] to [status]; returns how many lines changed. An empty [ids] runs no query. */
    fun setStatus(
        ids: Collection<Long>,
        status: ItemStatus,
    ): Int

    /** Inserts [item] as an OPEN, not transferred line and returns its id. */
    fun insert(item: NewOrderItem): Long

    /**
     * Row-locks the lines [ids] of session [sessionId] for a bill (a value-neutral `UPDATE`, one statement) and returns
     * how many of them belong to the session. Lines of another session are neither locked nor counted.
     */
    fun lockForBill(
        ids: Collection<Long>,
        sessionId: Long,
    ): Int

    /** Marks the lines [ids] PAID by bill [billId]; returns how many changed. */
    fun markPaid(
        ids: Collection<Long>,
        billId: Long,
    ): Int

    /** Inserts the options [extras] captured on their lines, in list order; an empty [extras] runs no query. */
    fun insertExtras(extras: List<NewItemExtra>)
}
