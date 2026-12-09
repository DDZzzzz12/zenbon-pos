package org.example.project.features.scheduler.data.repository

import kotlinx.datetime.LocalDateTime
import org.example.project.core.domain.enums.scheduler.JobStatus
import org.example.project.core.domain.enums.scheduler.ScheduledJobType
import org.example.project.core.domain.enums.scheduler.TriggerSource
import org.example.project.db.DatabaseEngine
import org.example.project.features.scheduler.domain.models.JobExecution
import org.example.project.features.scheduler.domain.repository.JobExecutionRepository
import org.example.project.platform.db.PlatformDatabases
import java.time.Instant
import java.util.UUID
import kotlin.uuid.ExperimentalUuidApi
import kotlin.uuid.Uuid
import kotlin.uuid.toJavaUuid
import kotlin.uuid.toKotlinUuid

/**
 * [JobExecutionRepository] on any [DatabaseEngine] (SQLite or PostgreSQL). Plain data access: never opens a
 * transaction (the scheduler services run it inside `Transactor.run`). [clock] gives the `finished_at` of
 * executions failed by orphan recovery.
 *
 * Stored enum names map back with `valueOf`, so a value no constant carries fails the read with
 * [IllegalArgumentException], as before.
 */
@OptIn(ExperimentalUuidApi::class)
class JobExecutionRepositoryImpl(
    engine: DatabaseEngine,
    private val clock: () -> Instant = { Instant.now() },
) : JobExecutionRepository {
    private val queries = PlatformDatabases.create(engine.driver).jobExecutionQueries

    override fun insertRunning(
        jobId: UUID,
        triggerSource: TriggerSource,
        startedAt: Instant,
    ): JobExecution = insert(JobExecution(UUID.randomUUID(), jobId, startedAt, null, JobStatus.RUNNING, triggerSource, null, null))

    override fun insertSkipped(
        jobId: UUID,
        triggerSource: TriggerSource,
        startedAt: Instant,
        reason: String,
    ): JobExecution = insert(JobExecution(UUID.randomUUID(), jobId, startedAt, startedAt, JobStatus.SKIPPED, triggerSource, null, reason))

    override fun markFinished(
        executionId: UUID,
        finishedAt: Instant,
        status: JobStatus,
        resultMessage: String?,
        errorMessage: String?,
    ) {
        val updated =
            queries
                .markFinished(
                    finishedAt = finishedAt.toUtcDateTime(),
                    status = status.name,
                    resultMessage = resultMessage,
                    errorMessage = errorMessage,
                    id = executionId.toKotlinUuid(),
                ).value
        if (updated == 0L) throw NoSuchElementException("Execution not found: $executionId")
    }

    override fun hasRunningFor(jobId: UUID): Boolean = queries.selectIdByJobAndStatus(jobId.toKotlinUuid(), JobStatus.RUNNING.name).executeAsOneOrNull() != null

    override fun countRunningExcludingType(excluding: ScheduledJobType): Int =
        queries.countByStatusExcludingType(JobStatus.RUNNING.name, excluding.name).executeAsOne().toInt()

    override fun markOrphanRunningAsFailed(reason: String): Int =
        queries
            .failAllInStatus(
                toStatus = JobStatus.FAILED.name,
                finishedAt = clock().toUtcDateTime(),
                errorMessage = reason,
                fromStatus = JobStatus.RUNNING.name,
            ).value
            .toInt()

    override fun recentForJob(
        jobId: UUID,
        limit: Int,
    ): List<JobExecution> = pageForJob(jobId, limit, 0)

    override fun pageForJob(
        jobId: UUID,
        limit: Int,
        offset: Int,
    ): List<JobExecution> = queries.selectPageForJob(jobId.toKotlinUuid(), limit.toLong(), offset.toLong(), ::toModel).executeAsList()

    override fun countForJob(jobId: UUID): Long = queries.countForJob(jobId.toKotlinUuid()).executeAsOne()

    override fun pruneExceeding(
        jobId: UUID,
        keep: Int,
    ): Int = queries.pruneForJob(jobId.toKotlinUuid(), keep.toLong()).value.toInt()

    private fun insert(execution: JobExecution): JobExecution {
        queries.insert(
            id = execution.id.toKotlinUuid(),
            jobId = execution.jobId.toKotlinUuid(),
            startedAt = execution.startedAt.toUtcDateTime(),
            finishedAt = execution.finishedAt?.toUtcDateTime(),
            status = execution.status.name,
            triggerSource = execution.triggerSource.name,
            resultMessage = execution.resultMessage,
            errorMessage = execution.errorMessage,
        )
        // As stored: the timestamps at the table's millisecond precision.
        return execution.copy(
            startedAt = execution.startedAt.toUtcDateTime().toUtcInstant(),
            finishedAt = execution.finishedAt?.toUtcDateTime()?.toUtcInstant(),
        )
    }

    @Suppress("LongParameterList")
    private fun toModel(
        id: Uuid,
        jobId: Uuid,
        startedAt: LocalDateTime,
        finishedAt: LocalDateTime?,
        status: String,
        triggerSource: String,
        resultMessage: String?,
        errorMessage: String?,
    ) = JobExecution(
        id = id.toJavaUuid(),
        jobId = jobId.toJavaUuid(),
        startedAt = startedAt.toUtcInstant(),
        finishedAt = finishedAt?.toUtcInstant(),
        status = JobStatus.valueOf(status),
        triggerSource = TriggerSource.valueOf(triggerSource),
        resultMessage = resultMessage,
        errorMessage = errorMessage,
    )
}
