package org.example.project.features.order.data.repository

import kotlinx.datetime.LocalDateTime
import org.example.project.db.DatabaseEngine
import org.example.project.ecr.db.EcrDatabases
import org.example.project.features.order.domain.models.ItemTransferRecord
import org.example.project.features.order.domain.repository.ItemTransferRepository
import org.example.project.utils.formatter.currentTimeStamp
import java.util.UUID
import kotlin.uuid.Uuid
import kotlin.uuid.toJavaUuid
import kotlin.uuid.toKotlinUuid

/**
 * [ItemTransferRepository]: [bySession], [between] and [insert] on any [DatabaseEngine] through the shared queries
 * (`ItemTransfer.sq`), inside the caller's transaction. Never opens a transaction; the calling service owns it.
 * [now] stamps `transfer_time`.
 */
class ItemTransferRepositoryImpl(
    private val engine: DatabaseEngine,
    private val now: () -> LocalDateTime = ::currentTimeStamp,
) : ItemTransferRepository {
    private val queries = EcrDatabases.create(engine.driver).itemTransferQueries

    override fun bySession(sessionId: Long): List<ItemTransferRecord> = queries.selectBySession(sessionId, ::record).executeAsList()

    override fun between(
        start: LocalDateTime,
        end: LocalDateTime,
    ): List<ItemTransferRecord> = queries.selectBetween(start, end, ::record).executeAsList()

    override fun insert(
        itemIds: List<Long>,
        fromSessionId: Long,
        toSessionId: Long,
        employeeId: UUID,
        reason: String?,
    ): Long {
        require(itemIds.isNotEmpty()) { "insert: itemIds must not be empty" }
        val transferTime = now()
        queries.insert(
            itemIds = itemIds,
            employeeId = employeeId.toKotlinUuid(),
            fromSessionId = fromSessionId,
            toSessionId = toSessionId,
            transferTime = transferTime,
            reason = reason,
        )
        return engine.sql.lastInsertId()
    }

    /** [orderItemIds] (the batch shape) wins over the legacy single [orderItemId]. */
    @Suppress("LongParameterList") // the column list of an item_transfer row
    private fun record(
        id: Long,
        orderItemId: Long?,
        orderItemIds: List<Long>?,
        employeeId: Uuid,
        fromSessionId: Long,
        toSessionId: Long,
        transferTime: LocalDateTime,
        reason: String?,
    ) = ItemTransferRecord(
        id = id,
        itemIds = orderItemIds ?: listOfNotNull(orderItemId),
        employeeId = employeeId.toJavaUuid(),
        fromSessionId = fromSessionId,
        toSessionId = toSessionId,
        transferTime = transferTime,
        reason = reason,
    )
}
