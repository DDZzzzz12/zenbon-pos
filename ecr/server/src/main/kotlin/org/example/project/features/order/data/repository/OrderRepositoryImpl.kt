package org.example.project.features.order.data.repository

import kotlinx.datetime.LocalDateTime
import org.example.project.core.domain.enums.order.OrderStatus
import org.example.project.core.domain.enums.tse.TseSigningStatus
import org.example.project.db.DatabaseEngine
import org.example.project.ecr.db.EcrDatabases
import org.example.project.features.order.domain.models.OrderRecord
import org.example.project.features.order.domain.repository.OrderRepository
import org.example.project.money.Decimal
import org.example.project.utils.formatter.currentTimeStamp
import org.example.project.utils.readInChunks
import org.example.project.utils.writeInChunks
import java.util.UUID
import kotlin.uuid.Uuid
import kotlin.uuid.toJavaUuid
import kotlin.uuid.toKotlinUuid

/**
 * [OrderRepository] on any [DatabaseEngine] through the shared queries (`Order.sq`). Never opens a transaction;
 * the calling service owns it. [now] is the clock the repository's writes stamp with.
 */
class OrderRepositoryImpl(
    private val engine: DatabaseEngine,
    private val now: () -> LocalDateTime = ::currentTimeStamp,
) : OrderRepository {
    private val queries = EcrDatabases.create(engine.driver).orderQueries

    override fun bySession(sessionId: Long): List<OrderRecord> = queries.selectBySession(sessionId, ::record).executeAsList()

    override fun countBySession(sessionId: Long): Long = queries.countBySession(sessionId).executeAsOne()

    override fun bySessions(sessionIds: Collection<Long>): List<OrderRecord> =
        sessionIds.readInChunks { chunk -> queries.selectBySessions(chunk, ::record).executeAsList() }.sortedBy {
            it.id
        }

    override fun findById(id: Long): OrderRecord? = queries.selectById(id, ::record).executeAsOneOrNull()

    override fun insert(
        orderNumber: String,
        employeeId: UUID,
        sessionId: Long,
        isTraining: Boolean,
        terminalId: Long,
    ): Long {
        queries.insert(
            orderNumber = orderNumber,
            employeeId = employeeId.toKotlinUuid(),
            sessionId = sessionId,
            orderTime = now(),
            orderTotal = Decimal.ZERO,
            isTraining = isTraining,
            terminalId = terminalId,
        )
        return engine.sql.lastInsertId()
    }

    override fun confirm(
        id: Long,
        total: Decimal,
    ): Boolean = queries.confirm(orderTotal = total, id = id).value == 1L

    override fun recordSigning(
        id: Long,
        tseTransactionId: Long?,
        status: TseSigningStatus,
    ): Boolean {
        val rows =
            if (tseTransactionId == null) {
                queries.setSigningStatus(status = status.name, id = id)
            } else {
                queries.recordSigning(tseTransactionId = tseTransactionId, status = status.name, id = id)
            }
        return rows.value == 1L
    }

    override fun setStatus(
        id: Long,
        status: OrderStatus,
    ): Boolean = queries.setStatus(status = status.name, id = id).value == 1L

    override fun hasPendingSigningOnTerminal(terminalId: Long): Boolean = queries.selectPendingOnTerminal(terminalId).executeAsOneOrNull() != null

    @Suppress("LongParameterList") // the column list of a t_order row
    private fun record(
        id: Long,
        orderNumber: String,
        employeeId: Uuid,
        tableSessionId: Long,
        tableNumber: String,
        orderStatus: String,
        orderTime: LocalDateTime,
        orderTotal: Decimal,
        tseTransactionId: Long?,
        tseSigningStatus: String,
        isTraining: Boolean,
        terminalId: Long?,
        zBonId: Long?,
    ) = OrderRecord(
        id = id,
        orderNumber = orderNumber,
        employeeId = employeeId.toJavaUuid(),
        tableSessionId = tableSessionId,
        tableNumber = tableNumber,
        orderStatus = OrderStatus.valueOf(orderStatus),
        orderTime = orderTime,
        orderTotal = orderTotal,
        tseTransactionId = tseTransactionId,
        tseSigningStatus = TseSigningStatus.valueOf(tseSigningStatus),
        isTraining = isTraining,
        terminalId = terminalId,
        zBonId = zBonId,
    )

    override fun unlinkedIdsUpTo(end: LocalDateTime): List<Long> = queries.selectUnlinkedIdsUpTo(end).executeAsList()

    override fun byZBons(zBonIds: Collection<Long>): List<OrderRecord> =
        zBonIds.readInChunks { chunk -> queries.selectByZBons(chunk, ::record).executeAsList() }.sortedBy { it.id }

    override fun unlinkedBetween(
        start: LocalDateTime,
        end: LocalDateTime,
    ): List<OrderRecord> = queries.selectUnlinkedBetween(start, end, ::record).executeAsList()

    override fun byIds(ids: Collection<Long>): List<OrderRecord> =
        ids.readInChunks { chunk -> queries.selectByIds(chunk, ::record).executeAsList() }.sortedBy { it.id }

    override fun stampZBon(
        ids: Collection<Long>,
        zBonId: Long,
    ): Int = ids.writeInChunks { chunk -> queries.stampZBon(zBonId = zBonId, ids = chunk).value }
}
