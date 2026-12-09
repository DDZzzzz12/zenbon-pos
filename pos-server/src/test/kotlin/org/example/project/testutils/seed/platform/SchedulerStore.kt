package org.example.project.testutils.seed.platform

import kotlinx.coroutines.runBlocking
import org.example.project.core.domain.enums.setting.RestoredPathSetting
import org.example.project.db.DatabaseEngine
import org.example.project.features.scheduler.data.repository.JobExecutionRepositoryImpl
import org.example.project.features.scheduler.data.repository.ScheduledJobRepositoryImpl
import org.example.project.features.scheduler.data.service.SchedulerEngine
import org.example.project.features.scheduler.domain.models.JobExecution
import org.example.project.features.scheduler.domain.models.ScheduledJob
import org.example.project.features.scheduler.domain.service.ScheduledJobExecutor
import java.util.UUID

/**
 * Scheduler rows on a TestDb [engine] (step 5 S4g), written and read through the real repositories, each call in its own
 * write transaction of the engine's transactor: the TestDb twin of `features/scheduler/SchedulerTestStore`, which stays
 * on the engine for `database/RestoreForeignPathsTest` until that folder moves.
 */
class SchedulerStore(
    private val engine: DatabaseEngine,
) {
    val jobs = ScheduledJobRepositoryImpl(engine)
    val executions = JobExecutionRepositoryImpl(engine)

    /** A [SchedulerEngine] on [engine], wired as the server wires it. */
    fun engine(
        executors: List<ScheduledJobExecutor>,
        pendingRestoredPaths: suspend () -> Set<RestoredPathSetting> = { emptySet() },
    ) = SchedulerEngine(
        jobRepo = jobs,
        execRepo = executions,
        executors = executors,
        tx = engine.transactor,
        writeLock = engine.writeLock,
        pendingRestoredPaths = pendingRestoredPaths,
    )

    fun <T> inTransaction(block: () -> T): T = runBlocking { engine.transactor.run(write = true, block = block) }

    fun seed(job: ScheduledJob): ScheduledJob = inTransaction { jobs.create(job) }

    fun job(id: UUID): ScheduledJob? = inTransaction { jobs.findById(id) }

    /** Every execution of [jobId], newest first. */
    fun executionsOf(jobId: UUID): List<JobExecution> = inTransaction { executions.pageForJob(jobId, Int.MAX_VALUE, 0) }
}
