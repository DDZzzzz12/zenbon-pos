package org.example.project.features.scheduler

import app.cash.sqldelight.db.QueryResult
import app.cash.sqldelight.db.SqlCursor
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import org.example.project.core.domain.enums.scheduler.JobStatus
import org.example.project.core.domain.enums.scheduler.ScheduledJobType
import org.example.project.core.locks.PlatformLocks
import org.example.project.db.DatabaseEngine
import org.example.project.db.LockKey
import org.example.project.db.WriteLock
import org.example.project.db.postgres.PostgresEngine
import org.example.project.db.testing.EmbeddedPostgresServer
import org.example.project.db.testing.ScratchDdl
import org.example.project.features.scheduler.data.service.SchedulerEngine
import org.example.project.features.scheduler.domain.models.ScheduledJob
import org.example.project.features.scheduler.domain.repository.JobExecutionRepository
import org.example.project.features.scheduler.domain.repository.ScheduledJobRepository
import org.example.project.features.scheduler.domain.service.ScheduledJobExecutor
import org.example.project.utils.TestOnlyApi
import org.junit.jupiter.api.Test
import java.io.File
import java.time.Instant
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * Runs [JobExecutionRepositoryContract] on PostgreSQL: a fresh embedded database per test with the
 * production-shaped schema from `:platform-pgcheck` (path from the `platform.pgSchema` system property).
 *
 * Also pins Review Focus 3, the dispatch race: two scheduler ticks (two [SchedulerEngine]s, as two
 * overlapping ticks or two servers on one database) dispatching the same due job. The check
 * (`hasRunningFor`) and the insert (`insertRunning`) are separate statements, so without a lock both
 * ticks can read "nothing running" and both start the job. Postgres does not serialise writers; only the
 * dispatch lock ([PlatformLocks.SCHEDULER_DISPATCH]) does.
 */
@OptIn(TestOnlyApi::class)
class JobExecutionRepositoryPostgresTest : JobExecutionRepositoryContract() {
    override fun newEngine(): DatabaseEngine {
        val dataSource = EmbeddedPostgresServer.newDatabase()
        val schema = File(requireNotNull(System.getProperty("platform.pgSchema")) { "platform.pgSchema is not set" })
        dataSource.connection.use { it.createStatement().execute(ScratchDdl.fromSq(schema)) }
        return PostgresEngine(dataSource)
    }

    @Test
    fun `two ticks dispatching one due job start it once, the second waiting on the dispatch lock`() {
        val race = race(engine.writeLock)

        assertEquals(1, race.running, "exactly one RUNNING execution; statuses ${race.statuses}")
        assertEquals(1, race.skipped, "the second tick records the overlap as SKIPPED; statuses ${race.statuses}")
        assertTrue(race.sawLockWaiter, "the second tick must have waited on advisory lock ${PlatformLocks.SCHEDULER_DISPATCH.id}")
        assertTrue(
            race.millisBetweenReads >= HOLD_MILLIS,
            "the second tick could read only after the first committed: ${race.millisBetweenReads} ms < $HOLD_MILLIS ms",
        )
    }

    /** Control: the same race with no lock really does start the job twice, so the test above can fail. */
    @Test
    fun `without the dispatch lock both ticks start the job`() {
        val race = race(NO_LOCK)

        assertEquals(2, race.running, "statuses ${race.statuses}")
        assertTrue(!race.sawLockWaiter)
        assertTrue(race.millisBetweenReads < HOLD_MILLIS, "both ticks read inside the window: ${race.millisBetweenReads} ms")
    }

    /**
     * The lock alone does not cover a dispatcher that read the job as due before another dispatcher ran it
     * to completion: by the time the late one holds the lock, nothing is RUNNING any more. Under the lock
     * the claim re-reads the job and starts nothing once its `next_run_at` has moved on.
     */
    @Test
    fun `a tick that gets the lock after another tick finished and advanced the job does not run it again`() {
        val jobId = seedJob(ScheduledJobType.BACKUP)
        val dueAsSeenEarly = runBlocking { engine.transactor.run { jobs.findDue(now) } }
        check(dueAsSeenEarly.map { it.id } == listOf(jobId)) { "the seeded job must be due" }
        val runs = AtomicInteger()
        val reread = CountDownLatch(1)
        val lateJobs =
            object : ScheduledJobRepository by jobs {
                override fun findDue(now: Instant): List<ScheduledJob> = dueAsSeenEarly

                override fun findById(id: UUID): ScheduledJob? = jobs.findById(id).also { reread.countDown() }
            }
        val first = engineFor(executions, engine.writeLock, countingExecutor(runs))
        val late = engineFor(executions, engine.writeLock, countingExecutor(runs), jobRepo = lateJobs)
        try {
            runBlocking { first.processDueJobs() }
            awaitStatuses(jobId) { it == listOf(JobStatus.SUCCESS) }
            awaitAdvanced(jobId, dueAsSeenEarly.single().nextRunAt)

            runBlocking { late.processDueJobs() }
            // The late tick has decided once it re-read the job, or once it started a second run.
            awaitStatuses(jobId) { it.size >= 2 || reread.count == 0L }
            Thread.sleep(SETTLE_MILLIS)

            assertEquals(listOf(JobStatus.SUCCESS), write { executions.pageForJob(jobId, 100, 0) }.map { it.status })
            assertEquals(1, runs.get(), "the job must have run exactly once")
        } finally {
            first.shutdown()
            late.shutdown()
        }
    }

    private fun awaitAdvanced(
        jobId: UUID,
        seenNextRunAt: Instant,
    ) {
        repeat(150) {
            if (write { jobs.findById(jobId) }?.nextRunAt != seenNextRunAt) return
            Thread.sleep(POLL_MILLIS)
        }
        error("job $jobId was never advanced past $seenNextRunAt")
    }

    private fun countingExecutor(runs: AtomicInteger) =
        object : ScheduledJobExecutor {
            override val type = ScheduledJobType.BACKUP
            override val historyRetention = 10
            override val labelKey = "TEST"

            override suspend fun execute(parametersJson: String): String {
                runs.incrementAndGet()
                return "done"
            }

            override fun validateParameters(parametersJson: String) {}

            override fun parameterSchema(): JsonElement = JsonObject(emptyMap())
        }

    private class RaceOutcome(
        val statuses: List<JobStatus>,
        val sawLockWaiter: Boolean,
        val millisBetweenReads: Long,
    ) {
        val running = statuses.count { it == JobStatus.RUNNING }
        val skipped = statuses.count { it == JobStatus.SKIPPED }
    }

    private fun race(writeLock: WriteLock): RaceOutcome {
        val jobId = seedJob(ScheduledJobType.BACKUP)
        val gated = GatedJobExecutions(executions, HOLD_MILLIS)
        val release = CountDownLatch(1)
        val ticks = List(2) { engineFor(gated, writeLock, blockingExecutor(release)) }
        try {
            runBlocking { ticks[0].processDueJobs() }
            check(gated.firstRead.await(10, TimeUnit.SECONDS)) { "the first tick never checked for a running execution" }
            runBlocking { ticks[1].processDueJobs() }

            val sawLockWaiter = pollForLockWaiter(HOLD_MILLIS)
            // Both ticks have decided once two rows exist; the executor is still blocked, so a RUNNING row
            // cannot have finished yet.
            val statuses = awaitStatuses(jobId) { it.size >= 2 }
            release.countDown()
            awaitStatuses(jobId) { rows -> JobStatus.RUNNING !in rows }
            return RaceOutcome(statuses, sawLockWaiter, gated.millisBetweenReads())
        } finally {
            release.countDown()
            ticks.forEach { it.shutdown() }
        }
    }

    private fun engineFor(
        execRepo: JobExecutionRepository,
        writeLock: WriteLock,
        executor: ScheduledJobExecutor,
        jobRepo: ScheduledJobRepository = jobs,
    ) = SchedulerEngine(
        jobRepo = jobRepo,
        execRepo = execRepo,
        executors = listOf(executor),
        tx = engine.transactor,
        writeLock = writeLock,
        clock = { now },
    )

    private fun blockingExecutor(release: CountDownLatch) =
        object : ScheduledJobExecutor {
            override val type = ScheduledJobType.BACKUP
            override val historyRetention = 10
            override val labelKey = "TEST"

            override suspend fun execute(parametersJson: String): String {
                check(release.await(30, TimeUnit.SECONDS)) { "never released" }
                return "done"
            }

            override fun validateParameters(parametersJson: String) {}

            override fun parameterSchema(): JsonElement = JsonObject(emptyMap())
        }

    /** True once `pg_locks` shows a session waiting (not granted) for the dispatch advisory lock. */
    private fun pollForLockWaiter(withinMillis: Long): Boolean {
        val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(withinMillis)
        while (System.nanoTime() < deadline) {
            if (lockWaiters() > 0L) return true
            Thread.sleep(POLL_MILLIS)
        }
        return false
    }

    private fun lockWaiters(): Long =
        runBlocking {
            engine.transactor.run {
                val count = { cursor: SqlCursor ->
                    cursor.next()
                    QueryResult.Value(cursor.getLong(0)!!)
                }
                engine.driver
                    .executeQuery(
                        null,
                        "SELECT COUNT(*) FROM pg_locks WHERE locktype = 'advisory' AND NOT granted " +
                            "AND classid = 0 AND objid = ${PlatformLocks.SCHEDULER_DISPATCH.id}",
                        count,
                        0,
                    ).value
            }
        }

    private fun awaitStatuses(
        jobId: UUID,
        done: (List<JobStatus>) -> Boolean,
    ): List<JobStatus> {
        repeat(150) {
            val statuses = write { executions.pageForJob(jobId, 100, 0) }.map { it.status }
            if (done(statuses)) return statuses
            Thread.sleep(POLL_MILLIS)
        }
        error("executions of $jobId never settled")
    }

    private companion object {
        const val HOLD_MILLIS = 1_500L
        const val POLL_MILLIS = 50L
        const val SETTLE_MILLIS = 500L
        val NO_LOCK =
            object : WriteLock {
                override fun lock(key: LockKey) = Unit

                override suspend fun <T> withSessionLock(
                    key: LockKey,
                    block: suspend () -> T,
                ): T = block()
            }
    }
}
