package org.example.project.features.scheduler

import kotlinx.coroutines.runBlocking
import org.example.project.core.domain.enums.scheduler.JobFrequency
import org.example.project.core.domain.enums.scheduler.JobStatus
import org.example.project.core.domain.enums.scheduler.ScheduledJobType
import org.example.project.core.domain.enums.scheduler.TriggerSource
import org.example.project.features.scheduler.data.service.SchedulerEngine
import org.example.project.features.scheduler.domain.models.ScheduledJob
import org.example.project.infrastructure.di.httpClientModule
import org.example.project.infrastructure.di.reposModuleOn
import org.example.project.infrastructure.di.serializationModule
import org.example.project.infrastructure.di.servicesModule
import org.example.project.testutils.seed.TestDbScope
import org.example.project.testutils.seed.platform.SchedulerStore
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import org.koin.core.context.GlobalContext
import org.koin.core.context.startKoin
import org.koin.core.context.stopKoin
import java.time.Instant
import java.util.UUID

/**
 * Integration tests for SchedulerEngine, on the test's own TestDb database.
 *
 * Each test sets up a fresh DB + Koin context directly (not via testApp/Ktor)
 * since these tests exercise engine internals without HTTP routes.
 *
 * Engine-level behaviour is tested by:
 * 1. Seeding state through the real repositories ([SchedulerStore])
 * 2. Calling engine.recoverOrphans() or engine.processDueJobs() (internal methods)
 * 3. Asserting resulting DB state
 */
@Tag("testdb")
@DisplayName("SchedulerEngine")
class SchedulerEngineTest {
    private lateinit var db: TestDbScope
    private lateinit var store: SchedulerStore

    @BeforeEach
    fun setUp() {
        db = TestDbScope.open()
        store = SchedulerStore(db.engine)
        startKoin {
            modules(serializationModule, httpClientModule, reposModuleOn { db.engine }, servicesModule)
        }
        db.seed.manager()
    }

    @AfterEach
    fun tearDown() {
        try {
            GlobalContext.getOrNull()?.get<SchedulerEngine>()?.shutdown()
        } finally {
            stopKoin()
            db.close()
        }
    }

    private fun makeJob(
        nextRunAt: Instant = Instant.now().minusSeconds(3600), // in the past = due
        enabled: Boolean = true,
        parametersJson: String = "{}",
    ): ScheduledJob =
        ScheduledJob(
            id = UUID.randomUUID(),
            name = "Test Job",
            type = ScheduledJobType.BACKUP,
            enabled = enabled,
            frequency = JobFrequency.DAILY,
            timeOfDay = "03:00",
            dayOfWeek = null,
            dayOfMonth = null,
            parametersJson = parametersJson,
            timezone = "Europe/Berlin",
            nextRunAt = nextRunAt,
            lastRunAt = null,
            lastStatus = null,
            createdAt = Instant.now(),
            updatedAt = Instant.now(),
        )

    private fun seedJob(job: ScheduledJob) {
        store.seed(job)
    }

    private fun seedRunningExecution(jobId: UUID): UUID =
        store
            .inTransaction {
                store.executions.insertRunning(jobId, TriggerSource.SCHEDULED, Instant.now().minusSeconds(300))
            }.id

    private fun statusesOf(jobId: UUID): List<String> = store.executionsOf(jobId).map { it.status.name }

    private fun getEngine(): SchedulerEngine = GlobalContext.get().get()

    // ─────────────────────────────────────────────────────────────────
    // 1. recoverOrphans marks orphan RUNNING as FAILED;
    //    missed enabled jobs get a SKIPPED exec and nextRunAt advanced
    // ─────────────────────────────────────────────────────────────────
    @Test
    fun `recoverOrphans marks orphan RUNNING as FAILED and creates SKIPPED for missed jobs`() {
        val job = makeJob(nextRunAt = Instant.now().minusSeconds(7200))
        seedJob(job)

        // Seed an orphan RUNNING execution
        val orphanExecId = seedRunningExecution(job.id)

        val engine = getEngine()
        runBlocking { engine.recoverOrphans() }

        // Orphan execution should now be FAILED
        val orphanExec = store.executionsOf(job.id).firstOrNull { it.id == orphanExecId }
        assertNotNull(orphanExec, "Orphan execution should still exist in DB")
        assertEquals(
            JobStatus.FAILED,
            orphanExec!!.status,
            "Orphan RUNNING execution should be marked FAILED",
        )
        assertNotNull(orphanExec.finishedAt, "FAILED execution should have finishedAt set")

        // Missed job should have a SKIPPED execution created by recoverOrphans
        val executions = statusesOf(job.id)
        assertTrue(
            executions.any { it == JobStatus.SKIPPED.name },
            "Expected at least one SKIPPED execution for missed job. Got: $executions",
        )

        // nextRunAt should be advanced to the future
        val updatedJob = store.job(job.id)
        assertNotNull(updatedJob)
        val nowEpochSec =
            java.time.Instant
                .now()
                .epochSecond
        val nextRunEpochSec = updatedJob!!.nextRunAt.epochSecond
        assertTrue(
            nextRunEpochSec > nowEpochSec,
            "nextRunAt should be advanced into the future",
        )
    }

    // ─────────────────────────────────────────────────────────────────
    // 2. processDueJobs records an execution and advances nextRunAt
    // ─────────────────────────────────────────────────────────────────
    @Test
    fun `processDueJobs creates execution record and advances nextRunAt`() {
        val originalNextRun = Instant.now().minusSeconds(60)
        val job = makeJob(nextRunAt = originalNextRun)
        seedJob(job)

        val engine = getEngine()
        runBlocking { engine.processDueJobs() }
        // Allow coroutine to complete
        Thread.sleep(1000)

        val executions = statusesOf(job.id)
        assertTrue(
            executions.isNotEmpty(),
            "Expected at least one execution record after processDueJobs",
        )

        // nextRunAt must have advanced beyond the original value
        val updatedJob = store.job(job.id)
        assertNotNull(updatedJob)
        val originalEpochSec = originalNextRun.epochSecond
        val updatedEpochSec = updatedJob!!.nextRunAt.epochSecond
        assertTrue(
            updatedEpochSec > originalEpochSec,
            "nextRunAt should be advanced. Original epoch: $originalEpochSec, Updated: $updatedEpochSec",
        )
    }

    // ─────────────────────────────────────────────────────────────────
    // 2a. A stored schedule that cannot be computed still records the finish
    // ─────────────────────────────────────────────────────────────────
    @Test
    fun `processDueJobs records the finish when the stored schedule is invalid`() {
        val originalNextRun = Instant.now().minusSeconds(60).truncatedTo(java.time.temporal.ChronoUnit.SECONDS)
        val job = makeJob(nextRunAt = originalNextRun).copy(timeOfDay = "not-a-time")
        seedJob(job)

        runBlocking { getEngine().processDueJobs() }
        Thread.sleep(1000)

        val statuses = statusesOf(job.id)
        assertEquals(1, statuses.size, "Expected exactly one execution. Got: $statuses")
        assertTrue(statuses.single() != JobStatus.RUNNING.name, "the run must not stay RUNNING. Got: $statuses")
        val updated = store.job(job.id)
        assertNotNull(updated)
        assertNotNull(updated!!.lastRunAt, "the finish must be recorded on the job card")
        assertEquals(originalNextRun, updated.nextRunAt, "an invalid schedule must not move nextRunAt")
    }

    // ─────────────────────────────────────────────────────────────────
    // 2b. A manual run records lastRunAt/lastStatus but leaves nextRunAt alone
    // ─────────────────────────────────────────────────────────────────
    @Test
    fun `runNow records lastRunAt and lastStatus without moving nextRunAt`() {
        val originalNextRun = Instant.now().plusSeconds(86_400).truncatedTo(java.time.temporal.ChronoUnit.SECONDS)
        val job = makeJob(nextRunAt = originalNextRun)
        seedJob(job)

        val exec = runBlocking { getEngine().runNow(job) }

        val updated = store.job(job.id)
        assertNotNull(updated)
        assertNotNull(updated!!.lastRunAt, "manual run must set lastRunAt")
        assertEquals(exec.status, updated.lastStatus)
        assertEquals(
            originalNextRun,
            updated.nextRunAt,
            "manual run must not touch nextRunAt",
        )
    }

    // ─────────────────────────────────────────────────────────────────
    // 3. Overlap guard: SKIPPED when previous run still RUNNING
    // ─────────────────────────────────────────────────────────────────
    @Test
    fun `processDueJobs inserts SKIPPED execution when previous run is still RUNNING`() {
        val job = makeJob(nextRunAt = Instant.now().minusSeconds(60))
        seedJob(job)

        // Seed an existing RUNNING execution to simulate overlap
        seedRunningExecution(job.id)

        val engine = getEngine()
        runBlocking { engine.processDueJobs() }
        Thread.sleep(300)

        val executions = statusesOf(job.id)
        assertTrue(
            executions.any { it == JobStatus.SKIPPED.name },
            "Expected a SKIPPED execution when overlap is detected. Got: $executions",
        )
    }

    // ─────────────────────────────────────────────────────────────────
    // 4. Executor exception → FAILED exec; engine does not crash
    // ─────────────────────────────────────────────────────────────────
    @Test
    fun `processDueJobs does not crash when executor encounters an error`() {
        // Use non-existent savePath to cause BackupJobExecutor to produce FAILED result
        val job =
            makeJob(
                nextRunAt = Instant.now().minusSeconds(60),
                parametersJson = """{"savePath":"/non-existent-xyz-path-12345","retentionCount":1}""",
            )
        seedJob(job)

        val engine = getEngine()
        // Must not throw
        runBlocking {
            try {
                engine.processDueJobs()
            } catch (e: Exception) {
                throw AssertionError("SchedulerEngine.processDueJobs() must not propagate exceptions", e)
            }
        }
        Thread.sleep(500)

        // At least one execution record should be created
        val executions = statusesOf(job.id)
        assertTrue(
            executions.isNotEmpty(),
            "Expected at least one execution record even when executor fails",
        )
    }

    // ─────────────────────────────────────────────────────────────────
    // 5. pruneExceeding keeps exactly historyRetention rows
    // ─────────────────────────────────────────────────────────────────
    @Test
    fun `after processDueJobs pruneExceeding keeps at most historyRetention execution rows`() {
        val retention = 30 // BackupJobExecutor.historyRetention
        val job = makeJob(nextRunAt = Instant.now().minusSeconds(60))
        seedJob(job)

        // Seed (retention - 1) = 29 old SUCCESS executions
        val baseTime = Instant.now().minusSeconds(3600 * 48)
        store.inTransaction {
            repeat(retention - 1) { i ->
                val t = baseTime.plusSeconds((i * 60).toLong())
                val running = store.executions.insertRunning(job.id, TriggerSource.SCHEDULED, t)
                store.executions.markFinished(running.id, t, JobStatus.SUCCESS, "historical-$i", null)
            }
        }

        val countBefore = store.inTransaction { store.executions.countForJob(job.id) }
        assertEquals(
            (retention - 1).toLong(),
            countBefore,
            "Should have seeded ${retention - 1} executions before test run",
        )

        // processDueJobs will add 1 more, then prune to retention
        val engine = getEngine()
        runBlocking { engine.processDueJobs() }
        Thread.sleep(1000)

        val countAfter = store.inTransaction { store.executions.countForJob(job.id) }
        assertTrue(
            countAfter <= retention.toLong(),
            "Expected at most $retention executions after prune (historyRetention=$retention), got $countAfter",
        )
    }
}
