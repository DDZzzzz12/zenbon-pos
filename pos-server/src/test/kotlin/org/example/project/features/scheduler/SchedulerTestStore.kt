package org.example.project.features.scheduler

import kotlinx.coroutines.runBlocking
import org.example.project.core.domain.enums.setting.RestoredPathSetting
import org.example.project.database.DatabaseFactory
import org.example.project.features.scheduler.data.repository.JobExecutionRepositoryImpl
import org.example.project.features.scheduler.data.repository.ScheduledJobRepositoryImpl
import org.example.project.features.scheduler.data.service.SchedulerEngine
import org.example.project.features.scheduler.domain.models.JobExecution
import org.example.project.features.scheduler.domain.models.ScheduledJob
import org.example.project.features.scheduler.domain.service.ScheduledJobExecutor
import java.util.UUID

/**
 * Scheduler rows for the pos-server tests (Postgres, the `postgres`-tagged ones), written and
 * read through the real repositories on the booted engine, each call in its own transaction.
 */
object SchedulerTestStore {
    private val bridge get() = DatabaseFactory.engine()
    val jobs get() = ScheduledJobRepositoryImpl(bridge)
    val executions get() = JobExecutionRepositoryImpl(bridge)

    /** A [SchedulerEngine] on the booted engine, wired as the server wires it. */
    fun engine(
        executors: List<ScheduledJobExecutor>,
        pendingRestoredPaths: suspend () -> Set<RestoredPathSetting> = { emptySet() },
    ) = SchedulerEngine(
        jobRepo = jobs,
        execRepo = executions,
        executors = executors,
        tx = bridge.transactor,
        writeLock = bridge.writeLock,
        pendingRestoredPaths = pendingRestoredPaths,
    )

    fun <T> inTransaction(block: () -> T): T = runBlocking { bridge.transactor.run(write = true, block = block) }

    fun seed(job: ScheduledJob): ScheduledJob = inTransaction { jobs.create(job) }

    fun job(id: UUID): ScheduledJob? = inTransaction { jobs.findById(id) }

    /** Every execution of [jobId], newest first. */
    fun executionsOf(jobId: UUID): List<JobExecution> = inTransaction { executions.pageForJob(jobId, Int.MAX_VALUE, 0) }
}
