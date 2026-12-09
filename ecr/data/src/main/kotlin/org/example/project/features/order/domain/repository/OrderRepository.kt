package org.example.project.features.order.domain.repository

import kotlinx.datetime.LocalDateTime
import org.example.project.core.domain.enums.order.OrderStatus
import org.example.project.core.domain.enums.tse.TseSigningStatus
import org.example.project.features.order.domain.models.OrderRecord
import org.example.project.money.Decimal
import java.util.UUID

/**
 * Order data access over a [org.example.project.db.DatabaseEngine]: reads return [OrderRecord]s, and the writes
 * are the order create's (insert, confirm) and the signing outcome's. Never opens a transaction (the calling
 * service owns it).
 */
interface OrderRepository {
    /** The orders placed on session [sessionId], by id. */
    fun bySession(sessionId: Long): List<OrderRecord>

    /** How many orders were placed on session [sessionId]. */
    fun countBySession(sessionId: Long): Long

    /** The orders of the sessions among [sessionIds], by id. An empty [sessionIds] runs no query. */
    fun bySessions(sessionIds: Collection<Long>): List<OrderRecord>

    fun findById(id: Long): OrderRecord?

    /**
     * Inserts a DRAFT order [orderNumber] on session [sessionId], placed by [employeeId] now, with a total of 0, an
     * unsigned (PENDING) Vorgang and the till [terminalId] it came from; returns its id. The number comes from
     * `OrderNumberAllocator.next` on the same transaction.
     */
    fun insert(
        orderNumber: String,
        employeeId: UUID,
        sessionId: Long,
        isTraining: Boolean,
        terminalId: Long,
    ): Long

    /** Writes order [id]'s [total] (at the column scale, 4) and CONFIRMED; false when [id] is unknown. */
    fun confirm(
        id: Long,
        total: Decimal,
    ): Boolean

    /**
     * Stamps order [id]'s signing [status] and links TSE transaction [tseTransactionId]; a null id leaves the
     * column as it is. False when [id] is unknown.
     */
    fun recordSigning(
        id: Long,
        tseTransactionId: Long?,
        status: TseSigningStatus,
    ): Boolean

    /** Sets order [id]'s status; false when [id] is unknown. */
    fun setStatus(
        id: Long,
        status: OrderStatus,
    ): Boolean

    /** True if terminal [terminalId] owns an order whose signing is PENDING. */
    fun hasPendingSigningOnTerminal(terminalId: Long): Boolean

    /**
     * The ids of every order in no Z-Bon yet placed up to [end] (inclusive), training orders and orders older than the
     * closing's period included (a closing adopts an order an earlier closing left behind); ascending.
     */
    fun unlinkedIdsUpTo(end: LocalDateTime): List<Long>

    /**
     * The orders the closings [zBonIds] took in (`zbon_id IN`), by id; any number of ids (the read is chunked), an empty
     * collection runs no query.
     */
    fun byZBons(zBonIds: Collection<Long>): List<OrderRecord>

    /**
     * The orders in no closing (`zbon_id IS NULL`) placed in [start]..[end], both inclusive, training orders included;
     * by id. The legacy rows the DSFinV-K export admits by a closing's window.
     */
    fun unlinkedBetween(
        start: LocalDateTime,
        end: LocalDateTime,
    ): List<OrderRecord>

    /** The orders among [ids] that exist, by id; any number of ids (the read is chunked), an empty collection runs no query. */
    fun byIds(ids: Collection<Long>): List<OrderRecord>

    /** Sets `zbon_id` of exactly the orders [ids] to [zBonId] and nothing else; returns the rows changed (repeated ids count once). */
    fun stampZBon(
        ids: Collection<Long>,
        zBonId: Long,
    ): Int
}
