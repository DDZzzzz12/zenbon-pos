package org.example.project.features.order.data.repository

import kotlinx.datetime.LocalDateTime
import org.example.project.core.domain.enums.tse.TseSigningStatus
import org.example.project.db.DatabaseEngine
import org.example.project.ecr.db.EcrDatabases
import org.example.project.features.order.domain.models.CancellationRecord
import org.example.project.features.order.domain.models.NewCancellation
import org.example.project.features.order.domain.repository.CancellationRepository
import org.example.project.utils.IN_LIST_CHUNK
import org.example.project.utils.formatter.currentTimeStamp
import org.example.project.utils.readInChunks
import org.example.project.utils.writeInChunks
import kotlin.uuid.Uuid
import kotlin.uuid.toJavaUuid
import kotlin.uuid.toKotlinUuid

/**
 * [CancellationRepository] on any [DatabaseEngine] through the shared queries (`Cancellation.sq`), inside the
 * caller's transaction. Never opens a transaction; the calling service owns it. [now] stamps `created_at`.
 */
class CancellationRepositoryImpl(
    engine: DatabaseEngine,
    private val now: () -> LocalDateTime = ::currentTimeStamp,
) : CancellationRepository {
    private val queries = EcrDatabases.create(engine.driver).cancellationQueries

    override fun createdBetween(
        start: LocalDateTime,
        end: LocalDateTime,
        includeTraining: Boolean,
    ): List<CancellationRecord> = queries.selectCreatedBetween(start, end, includeTraining, ::record).executeAsList()

    override fun insertBatch(rows: List<NewCancellation>) {
        if (rows.isEmpty()) return
        val createdAt = now()
        rows.forEach { row ->
            queries.insert(
                orderItemId = row.orderItemId,
                reason = row.reason,
                employeeId = row.employeeId.toKotlinUuid(),
                createdAt = createdAt,
                isTraining = row.isTraining,
                batchId = row.batchId,
            )
        }
    }

    override fun recordSigning(
        batchId: String,
        tseTransactionId: Long?,
        status: TseSigningStatus,
    ): Int {
        if (tseTransactionId == null) return setSigningStatus(batchId, status)
        return queries.recordSigning(tseTransactionId = tseTransactionId, status = status.name, batchId = batchId).value.toInt()
    }

    override fun setSigningStatus(
        batchId: String,
        status: TseSigningStatus,
    ): Int = queries.setSigningStatus(status = status.name, batchId = batchId).value.toInt()

    override fun recordSigningOfLegacyItems(
        orderItemIds: List<Long>,
        tseTransactionId: Long?,
        status: TseSigningStatus,
    ): Int =
        orderItemIds.distinct().chunked(IN_LIST_CHUNK).sumOf { chunk ->
            val rows =
                if (tseTransactionId == null) {
                    queries.recordSigningOfLegacyItemsStatus(status = status.name, orderItemIds = chunk)
                } else {
                    queries.recordSigningOfLegacyItemsLinked(tseTransactionId = tseTransactionId, status = status.name, orderItemIds = chunk)
                }
            rows.value.toInt()
        }

    override fun deleteBatch(batchId: String): Int = queries.deleteBatch(batchId).value.toInt()

    @Suppress("LongParameterList") // the column list of a cancellation row
    private fun record(
        id: Long,
        orderItemId: Long,
        reason: String?,
        employeeId: Uuid,
        createdAt: LocalDateTime,
        tseSigningStatus: String,
        isTraining: Boolean,
        batchId: String?,
        zBonId: Long?,
        tseTransactionId: Long?,
    ) = CancellationRecord(
        id = id,
        orderItemId = orderItemId,
        reason = reason,
        employeeId = employeeId.toJavaUuid(),
        createdAt = createdAt,
        tseSigningStatus = TseSigningStatus.valueOf(tseSigningStatus),
        isTraining = isTraining,
        batchId = batchId,
        zBonId = zBonId,
        tseTransactionId = tseTransactionId,
    )

    override fun unclosedCreatedAfter(start: LocalDateTime): List<CancellationRecord> = queries.selectUnclosedCreatedAfter(start, ::record).executeAsList()

    override fun byZBons(zBonIds: Collection<Long>): List<CancellationRecord> =
        zBonIds.readInChunks { chunk -> queries.selectByZBons(chunk, ::record).executeAsList() }.sortedBy { it.id }

    // Chunked by item, so every cancellation of an item falls in one chunk; an item keeps its only one (singleOrNull).
    override fun byOrderItemIds(orderItemIds: Collection<Long>): Map<Long, CancellationRecord> =
        orderItemIds
            .readInChunks { chunk -> queries.selectByOrderItemIds(chunk, ::record).executeAsList() }
            .groupBy { it.orderItemId }
            .mapNotNull { (item, rows) -> rows.singleOrNull()?.let { item to it } }
            .toMap()

    override fun stampZBon(
        ids: Collection<Long>,
        zBonId: Long,
    ): Int = ids.writeInChunks { chunk -> queries.stampZBon(zBonId = zBonId, ids = chunk).value }
}
