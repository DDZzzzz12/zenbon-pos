package org.example.project.features.scheduler.data.repository

import kotlinx.datetime.LocalDateTime
import org.example.project.core.domain.enums.scheduler.JobFrequency
import org.example.project.core.domain.enums.scheduler.JobStatus
import org.example.project.core.domain.enums.scheduler.ScheduledJobType
import org.example.project.db.DatabaseEngine
import org.example.project.features.scheduler.domain.models.ScheduledJob
import org.example.project.features.scheduler.domain.repository.ScheduledJobRepository
import org.example.project.platform.db.PlatformDatabases
import java.time.Instant
import java.util.UUID
import kotlin.uuid.ExperimentalUuidApi
import kotlin.uuid.Uuid
import kotlin.uuid.toJavaUuid
import kotlin.uuid.toKotlinUuid

/**
 * [ScheduledJobRepository] on any [DatabaseEngine] (SQLite or PostgreSQL). Plain data access: never opens a
 * transaction (the scheduler services run it inside `Transactor.run`). [clock] stamps `updated_at` on
 * every update; a created job keeps the timestamps it carries.
 *
 * Timestamps are UTC wall-clock `timestamp` values at millisecond precision, as the former Exposed version wrote
 * them. Stored enum names map back with `valueOf`, so a value no constant carries fails the read with
 * [IllegalArgumentException], as before.
 */
@OptIn(ExperimentalUuidApi::class)
class ScheduledJobRepositoryImpl(
    engine: DatabaseEngine,
    private val clock: () -> Instant = { Instant.now() },
) : ScheduledJobRepository {
    private val queries = PlatformDatabases.create(engine.driver).scheduledJobQueries

    override fun findAll(): List<ScheduledJob> = queries.selectAll(::toModel).executeAsList()

    override fun findById(id: UUID): ScheduledJob? = queries.selectById(id.toKotlinUuid(), ::toModel).executeAsOneOrNull()

    override fun findByType(type: ScheduledJobType): ScheduledJob? = queries.selectByType(type.name, ::toModel).executeAsOneOrNull()

    override fun findDue(now: Instant): List<ScheduledJob> = queries.selectDue(now.toUtcDateTime(), ::toModel).executeAsList()

    override fun create(job: ScheduledJob): ScheduledJob {
        queries.insert(
            id = job.id.toKotlinUuid(),
            name = job.name,
            type = job.type.name,
            enabled = job.enabled,
            frequency = job.frequency.name,
            timeOfDay = job.timeOfDay,
            dayOfWeek = job.dayOfWeek?.toLong(),
            dayOfMonth = job.dayOfMonth?.toLong(),
            parametersJson = job.parametersJson,
            timezone = job.timezone,
            nextRunAt = job.nextRunAt.toUtcDateTime(),
            lastRunAt = job.lastRunAt?.toUtcDateTime(),
            lastStatus = job.lastStatus?.name,
            createdAt = job.createdAt.toUtcDateTime(),
            updatedAt = job.updatedAt.toUtcDateTime(),
        )
        return requireJob(job.id)
    }

    override fun update(job: ScheduledJob): ScheduledJob {
        val updated =
            queries
                .update(
                    name = job.name,
                    type = job.type.name,
                    enabled = job.enabled,
                    frequency = job.frequency.name,
                    timeOfDay = job.timeOfDay,
                    dayOfWeek = job.dayOfWeek?.toLong(),
                    dayOfMonth = job.dayOfMonth?.toLong(),
                    parametersJson = job.parametersJson,
                    timezone = job.timezone,
                    nextRunAt = job.nextRunAt.toUtcDateTime(),
                    lastRunAt = job.lastRunAt?.toUtcDateTime(),
                    lastStatus = job.lastStatus?.name,
                    createdAt = job.createdAt.toUtcDateTime(),
                    updatedAt = stamp(),
                    id = job.id.toKotlinUuid(),
                ).value
        if (updated == 0L) throw notFound(job.id)
        return requireJob(job.id)
    }

    override fun delete(id: UUID): Boolean = queries.deleteById(id.toKotlinUuid()).value > 0L

    override fun updateScheduleState(
        id: UUID,
        nextRunAt: Instant,
        lastRunAt: Instant?,
        lastStatus: String?,
    ) {
        // SQLDelight types a COALESCE argument as plain text, so the timestamp is encoded with the column's
        // own adapter here.
        val updated =
            queries
                .updateScheduleState(
                    nextRunAt = nextRunAt.toUtcDateTime(),
                    lastRunAt = lastRunAt?.let { PlatformDatabases.scheduledJobs.last_run_atAdapter.encode(it.toUtcDateTime()) },
                    lastStatus = lastStatus,
                    updatedAt = stamp(),
                    id = id.toKotlinUuid(),
                ).value
        if (updated == 0L) throw notFound(id)
    }

    override fun recordLastRun(
        id: UUID,
        lastRunAt: Instant,
        lastStatus: String,
    ) {
        val updated =
            queries
                .recordLastRun(
                    lastRunAt = lastRunAt.toUtcDateTime(),
                    lastStatus = lastStatus,
                    updatedAt = stamp(),
                    id = id.toKotlinUuid(),
                ).value
        if (updated == 0L) throw notFound(id)
    }

    private fun requireJob(id: UUID): ScheduledJob = findById(id) ?: throw notFound(id)

    private fun notFound(id: UUID) = NoSuchElementException("ScheduledJob not found: $id")

    private fun stamp(): LocalDateTime = clock().toUtcDateTime()

    @Suppress("LongParameterList")
    private fun toModel(
        id: Uuid,
        name: String,
        type: String,
        enabled: Boolean,
        frequency: String,
        timeOfDay: String,
        dayOfWeek: Long?,
        dayOfMonth: Long?,
        parametersJson: String,
        timezone: String,
        nextRunAt: LocalDateTime,
        lastRunAt: LocalDateTime?,
        lastStatus: String?,
        createdAt: LocalDateTime,
        updatedAt: LocalDateTime,
    ) = ScheduledJob(
        id = id.toJavaUuid(),
        name = name,
        type = ScheduledJobType.valueOf(type),
        enabled = enabled,
        frequency = JobFrequency.valueOf(frequency),
        timeOfDay = timeOfDay,
        dayOfWeek = dayOfWeek?.toInt(),
        dayOfMonth = dayOfMonth?.toInt(),
        parametersJson = parametersJson,
        timezone = timezone,
        nextRunAt = nextRunAt.toUtcInstant(),
        lastRunAt = lastRunAt?.toUtcInstant(),
        lastStatus = lastStatus?.let { JobStatus.valueOf(it) },
        createdAt = createdAt.toUtcInstant(),
        updatedAt = updatedAt.toUtcInstant(),
    )
}
