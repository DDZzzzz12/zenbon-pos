package org.example.project.features.order.domain.repository

/**
 * The order-number counter (`order_number_sequence`, one row per prefix) and the order numbers it must
 * start past. Never opens a transaction: [org.example.project.features.order.data.service.OrderNumberAllocator]
 * owns the seed's, and an issuance runs on the order's.
 */
interface OrderNumberSequenceRepository {
    /** The counter's `next_value` for [prefix], or null before it is seeded. */
    fun find(prefix: String): Long?

    /** Creates the counter row for [prefix] at [nextValue]; a second insert for one prefix fails on its unique index. */
    fun insert(
        prefix: String,
        nextValue: Long,
    )

    /** Adds one to the counter of [prefix], taking its row lock to the end of the transaction; false when there is no row. */
    fun increment(prefix: String): Boolean

    /** The highest N among the issued `<prefix>-…-N` order numbers, 0 when there is none. */
    fun highestIssued(prefix: String): Long

    /** The highest `t_order.id`, 0 when there is no order. */
    fun maxOrderId(): Long
}
