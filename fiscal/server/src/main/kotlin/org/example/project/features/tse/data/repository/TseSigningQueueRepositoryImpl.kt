package org.example.project.features.tse.data.repository

import kotlinx.datetime.DateTimeUnit
import kotlinx.datetime.LocalDateTime
import kotlinx.datetime.minus
import kotlinx.datetime.toInstant
import kotlinx.datetime.toLocalDateTime
import org.example.project.core.domain.enums.tse.TseEntityType
import org.example.project.core.domain.enums.tse.TseSigningStatus
import org.example.project.db.DatabaseEngine
import org.example.project.features.tse.domain.models.NewTseSigningQueueEntry
import org.example.project.features.tse.domain.models.TseSigningQueueRecord
import org.example.project.features.tse.domain.repository.TseSigningQueueRepository
import org.example.project.fiscal.db.FiscalDatabases
import org.example.project.utils.formatter.currentTimeStamp
import org.example.project.utils.formatter.getTimeZone
import org.slf4j.LoggerFactory

/**
 * [TseSigningQueueRepository] on any [DatabaseEngine] (SQLite or PostgreSQL). Never opens a
 * transaction: every call runs in the caller's. [now] is the shop clock: it stamps `created_at`, `last_attempt_at` and
 * `signed_at`, and is the "now" of the ready query's retry time and lease, read in the shop's time zone.
 *
 * Every mark is one `UPDATE` that sets only the columns that mark owns (follow-up 3), and `retry_count` is counted in
 * SQL (`retry_count + 1`): an operator's retry racing the worker can no longer write back a stale `retry_count` or a
 * null `tse_transaction_id`, as the former read-modify-write of the whole row could. No statement keeps a column "when
 * the parameter is null" over a TIMESTAMP (not safe on SQLite): a mark writes an explicit value or leaves the column
 * out. A mark returns the row as read after its `UPDATE`, or null when no row has that id.
 */
class TseSigningQueueRepositoryImpl(
    private val engine: DatabaseEngine,
    private val now: () -> LocalDateTime = ::currentTimeStamp,
) : TseSigningQueueRepository {
    private val logger = LoggerFactory.getLogger(TseSigningQueueRepositoryImpl::class.java)
    private val queries = FiscalDatabases.create(engine.driver).tseSigningQueueQueries

    override fun create(new: NewTseSigningQueueEntry): TseSigningQueueRecord {
        logger.debug("Creating TSE signing queue entry for ${new.entityType}: ${new.referenceId}")
        queries.insert(
            referenceId = new.referenceId,
            openTseTransactionNumber = new.openTseTransactionNumber,
            entityType = new.entityType.name,
            processType = new.processType,
            processData = new.processData,
            clientId = new.clientId,
            signingStatus = TseSigningStatus.PENDING.name,
            retryCount = 0,
            maxRetries = MAX_RETRIES,
            createdAt = now(),
            priority = new.priority.toLong(),
        )
        val id = engine.sql.lastInsertId()
        val stored = checkNotNull(findById(id)) { "TSE signing queue entry $id not readable right after its insert" }
        logger.info("TSE signing queue entry created: ID=$id, ${new.entityType}: ${new.referenceId}")
        return stored
    }

    override fun findById(id: Long): TseSigningQueueRecord? = queries.selectById(id, ::record).executeAsOneOrNull()

    override fun findByReference(
        referenceId: String,
        entityType: TseEntityType,
    ): TseSigningQueueRecord? = queries.selectByReference(referenceId, entityType.name, ::record).executeAsOneOrNull()

    override fun findActiveByReference(
        referenceId: String,
        entityType: TseEntityType,
    ): TseSigningQueueRecord? = queries.selectActiveByReference(referenceId, entityType.name, ::record).executeAsOneOrNull()

    override fun existsForReference(
        referenceId: String,
        entityType: TseEntityType,
    ): Boolean = queries.countByReference(referenceId, entityType.name).executeAsOne() > 0L

    override fun findReadyForProcessing(
        limit: Int,
        ignoreBackoff: Boolean,
    ): List<TseSigningQueueRecord> {
        logger.debug("Finding TSE signing queue entries ready for processing (limit: $limit)")
        val now = now()
        // A PROCESSING entry whose lease has expired is claimable again: the status is committed BEFORE the device
        // call, so a crash mid-signing would otherwise leave a fiscal Vorgang unsigned forever. See
        // TseSigningQueueRepository.PROCESSING_LEASE_MINUTES.
        val zone = getTimeZone()
        val leaseExpiry =
            now
                .toInstant(zone)
                .minus(TseSigningQueueRepository.PROCESSING_LEASE_MINUTES, DateTimeUnit.MINUTE)
                .toLocalDateTime(zone)
        val query =
            if (ignoreBackoff) {
                queries.selectReadyIgnoringBackoff(leaseExpiry, limit.toLong(), ::record)
            } else {
                queries.selectReady(now, leaseExpiry, limit.toLong(), ::record)
            }
        return query.executeAsList()
    }

    override fun findOldestAwaitingSigning(): TseSigningQueueRecord? = queries.selectOldestAwaiting(::record).executeAsOneOrNull()

    override fun findByStatus(
        status: TseSigningStatus,
        limit: Int,
        offset: Int,
    ): List<TseSigningQueueRecord> = queries.selectByStatus(status.name, limit.toLong(), offset.toLong(), ::record).executeAsList()

    override fun findByEntityType(
        entityType: TseEntityType,
        limit: Int,
        offset: Int,
    ): List<TseSigningQueueRecord> = queries.selectByEntityType(entityType.name, limit.toLong(), offset.toLong(), ::record).executeAsList()

    override fun updateStatus(
        id: Long,
        status: TseSigningStatus,
        error: String?,
        errorCode: String?,
    ): TseSigningQueueRecord? {
        if (queries.setStatus(status.name, id).value == 0L) return null
        if (error != null) queries.setLastError(error, id)
        if (errorCode != null) queries.setLastErrorCode(errorCode, id)
        logger.info("TSE signing queue entry updated: ID=$id, status=$status")
        return findById(id)
    }

    override fun markAsProcessing(id: Long): TseSigningQueueRecord? = readAfter(id, queries.markProcessing(now(), id).value)

    override fun markAsSigned(
        id: Long,
        tseTransactionId: Long,
    ): TseSigningQueueRecord? = readAfter(id, queries.markSigned(now(), tseTransactionId, id).value)

    override fun markForRetry(
        id: Long,
        error: String,
        errorCode: String?,
        nextRetryAt: LocalDateTime,
    ): TseSigningQueueRecord? = readAfter(id, queries.markRetry(error, errorCode, nextRetryAt, id).value)

    override fun markForRetryUncounted(
        id: Long,
        error: String,
        errorCode: String?,
        nextRetryAt: LocalDateTime,
    ): TseSigningQueueRecord? = readAfter(id, queries.markRetryUncounted(error, errorCode, nextRetryAt, id).value)

    override fun markAsFailed(
        id: Long,
        error: String,
        errorCode: String?,
    ): TseSigningQueueRecord? {
        val failed = readAfter(id, queries.markFailed(error, errorCode, id).value)
        if (failed != null) logger.warn("TSE signing queue entry marked as failed: ID=$id, error=$error")
        return failed
    }

    override fun allowOneMoreAttempt(id: Long): Boolean = queries.allowOneMoreAttempt(id).value > 0L

    override fun cancel(id: Long): TseSigningQueueRecord? = readAfter(id, queries.setStatus(TseSigningStatus.CANCELLED.name, id).value)

    override fun getStatusCounts(): Map<TseSigningStatus, Long> {
        val stored = queries.countByStatusGrouped { status, count -> status to count }.executeAsList().toMap()
        return TseSigningStatus.entries.associateWith { stored[it.name] ?: 0L }
    }

    override fun deleteOldEntries(
        olderThan: LocalDateTime,
        statuses: List<TseSigningStatus>,
    ): Int {
        if (statuses.isEmpty()) return 0
        val deletedCount = queries.deleteOld(olderThan, statuses.map { it.name }).value.toInt()
        logger.info("Deleted $deletedCount old TSE signing queue entries")
        return deletedCount
    }

    /** Entry [id] as stored after a mark that changed [updatedRows] rows; null when the mark found no such entry. */
    private fun readAfter(
        id: Long,
        updatedRows: Long,
    ): TseSigningQueueRecord? = if (updatedRows == 0L) null else findById(id)

    /** One row of the explicit column list every select in `TseSigningQueue.sq` shares, in the record's order. */
    @Suppress("LongParameterList")
    private fun record(
        id: Long,
        referenceId: String,
        openTseTransactionNumber: Long?,
        entityType: String,
        processType: String,
        processData: String,
        clientId: String,
        signingStatus: String,
        retryCount: Long,
        maxRetries: Long,
        lastError: String?,
        lastErrorCode: String?,
        createdAt: LocalDateTime,
        lastAttemptAt: LocalDateTime?,
        signedAt: LocalDateTime?,
        nextRetryAt: LocalDateTime?,
        priority: Long,
        tseTransactionId: Long?,
    ) = TseSigningQueueRecord(
        id = id,
        referenceId = referenceId,
        openTseTransactionNumber = openTseTransactionNumber,
        entityType = TseEntityType.valueOf(entityType),
        processType = processType,
        processData = processData,
        clientId = clientId,
        signingStatus = TseSigningStatus.valueOf(signingStatus),
        retryCount = retryCount.toInt(),
        maxRetries = maxRetries.toInt(),
        lastError = lastError,
        lastErrorCode = lastErrorCode,
        createdAt = createdAt,
        lastAttemptAt = lastAttemptAt,
        signedAt = signedAt,
        nextRetryAt = nextRetryAt,
        priority = priority.toInt(),
        tseTransactionId = tseTransactionId,
    )

    private companion object {
        const val MAX_RETRIES = 10L
    }
}
