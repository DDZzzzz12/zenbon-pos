package org.example.project.features.scheduler

import kotlinx.coroutines.runBlocking
import org.example.project.core.domain.enums.scheduler.JobFrequency
import org.example.project.core.domain.enums.scheduler.JobStatus
import org.example.project.core.domain.enums.scheduler.ScheduledJobType
import org.example.project.core.domain.enums.scheduler.TriggerSource
import org.example.project.db.DatabaseEngine
import org.example.project.features.scheduler.data.repository.JobExecutionRepositoryImpl
import org.example.project.features.scheduler.data.repository.ScheduledJobRepositoryImpl
import org.example.project.features.scheduler.domain.models.JobExecution
import org.example.project.features.scheduler.domain.models.ScheduledJob
import org.example.project.features.scheduler.domain.repository.JobExecutionRepository
import org.example.project.features.scheduler.domain.repository.ScheduledJobRepository
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import java.time.Instant
import java.util.UUID
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Behaviour [JobExecutionRepositoryImpl] must show on every engine. Subclasses supply a fresh, empty
 * database with the platform schema per test through [newEngine]. Every call runs inside the engine's own
 * write transaction, as the services run it. Executions reference a job, so each test creates its jobs
 * through [ScheduledJobRepositoryImpl] first.
 */
abstract class JobExecutionRepositoryContract {
    abstract fun newEngine(): DatabaseEngine

    /** Cleanup that must run once the engine is closed (deleting a database file). */
    protected open fun afterEngineClosed() = Unit

    protected lateinit var engine: DatabaseEngine
    protected lateinit var jobs: ScheduledJobRepository
    protected lateinit var executions: JobExecutionRepository

    /** The repositories' clock: fixed, so the orphan recovery's `finished_at` is predictable. */
    protected val now: Instant = Instant.parse("2026-11-04T08:00:00.250Z")

    @BeforeEach
    fun setUpContract() {
        engine = newEngine()
        jobs = ScheduledJobRepositoryImpl(engine) { now }
        executions = JobExecutionRepositoryImpl(engine) { now }
    }

    @AfterEach
    fun closeEngine() {
        engine.close()
        afterEngineClosed()
    }

    protected fun <T> write(block: () -> T): T = runBlocking { engine.transactor.run(write = true, block = block) }

    protected fun seedJob(type: ScheduledJobType = ScheduledJobType.BACKUP): UUID =
        write {
            jobs
                .create(
                    ScheduledJob(
                        id = UUID.randomUUID(),
                        name = type.name,
                        type = type,
                        enabled = true,
                        frequency = JobFrequency.DAILY,
                        timeOfDay = "03:00",
                        dayOfWeek = null,
                        dayOfMonth = null,
                        parametersJson = "{}",
                        timezone = "Europe/Berlin",
                        nextRunAt = now.minusSeconds(60),
                        lastRunAt = null,
                        lastStatus = null,
                        createdAt = now,
                        updatedAt = now,
                    ),
                ).id
        }

    private fun at(minute: Int): Instant = Instant.parse("2026-11-03T10:00:00Z").plusSeconds(minute * 60L)

    /** A finished SUCCESS execution started at [startedAt]. */
    private fun seedFinished(
        jobId: UUID,
        startedAt: Instant,
    ): UUID =
        write {
            val running = executions.insertRunning(jobId, TriggerSource.SCHEDULED, startedAt)
            executions.markFinished(running.id, startedAt.plusSeconds(5), JobStatus.SUCCESS, "ok", null)
            running.id
        }

    private fun all(jobId: UUID): List<JobExecution> = write { executions.pageForJob(jobId, 1_000, 0) }

    @Test
    fun `insertRunning stores a RUNNING execution without a finish`() {
        val jobId = seedJob()
        val startedAt = Instant.parse("2026-11-04T07:00:00.123Z")

        val inserted = write { executions.insertRunning(jobId, TriggerSource.MANUAL, startedAt) }

        val expected = JobExecution(inserted.id, jobId, startedAt, null, JobStatus.RUNNING, TriggerSource.MANUAL, null, null)
        assertEquals(expected, inserted)
        assertEquals(listOf(expected), all(jobId))
    }

    @Test
    fun `insertSkipped stores a SKIPPED execution finished when it started, with the reason as error`() {
        val jobId = seedJob()
        val startedAt = Instant.parse("2026-11-04T07:00:00Z")

        val inserted = write { executions.insertSkipped(jobId, TriggerSource.SCHEDULED, startedAt, "previous run still in progress") }

        val expected =
            JobExecution(
                inserted.id,
                jobId,
                startedAt,
                startedAt,
                JobStatus.SKIPPED,
                TriggerSource.SCHEDULED,
                null,
                "previous run still in progress",
            )
        assertEquals(expected, inserted)
        assertEquals(listOf(expected), all(jobId))
    }

    @Test
    fun `markFinished records the outcome`() {
        val jobId = seedJob()
        val running = write { executions.insertRunning(jobId, TriggerSource.SCHEDULED, at(0)) }

        write { executions.markFinished(running.id, at(1), JobStatus.FAILED, "half", "disk full") }

        assertEquals(listOf(running.copy(finishedAt = at(1), status = JobStatus.FAILED, resultMessage = "half", errorMessage = "disk full")), all(jobId))
    }

    @Test
    fun `markFinished of an unknown execution fails`() {
        assertFailsWith<NoSuchElementException> {
            write { executions.markFinished(UUID.randomUUID(), now, JobStatus.SUCCESS, null, null) }
        }
    }

    @Test
    fun `hasRunningFor sees only a RUNNING execution of that job`() {
        val jobId = seedJob(ScheduledJobType.BACKUP)
        val otherJob = seedJob(ScheduledJobType.UPDATE_CHECK)
        seedFinished(jobId, at(0))
        write { executions.insertRunning(otherJob, TriggerSource.SCHEDULED, at(1)) }

        assertFalse(write { executions.hasRunningFor(jobId) })

        write { executions.insertRunning(jobId, TriggerSource.SCHEDULED, at(2)) }
        assertTrue(write { executions.hasRunningFor(jobId) })
    }

    // countRunningExcludingType: folded in from pos-server's JobExecutionRepositoryTest. Without the
    // exclusion the nightly update check counts its own RUNNING row and refuses every update forever.

    @Test
    fun `the excluded job's own running execution is not counted`() {
        val updateCheck = seedJob(ScheduledJobType.UPDATE_CHECK)
        write { executions.insertRunning(updateCheck, TriggerSource.SCHEDULED, at(0)) }

        assertEquals(0, write { executions.countRunningExcludingType(ScheduledJobType.UPDATE_CHECK) })
    }

    @Test
    fun `another job's running execution is still counted`() {
        val updateCheck = seedJob(ScheduledJobType.UPDATE_CHECK)
        val backup = seedJob(ScheduledJobType.BACKUP)
        write {
            executions.insertRunning(updateCheck, TriggerSource.SCHEDULED, at(0))
            executions.insertRunning(backup, TriggerSource.SCHEDULED, at(0))
        }

        assertEquals(1, write { executions.countRunningExcludingType(ScheduledJobType.UPDATE_CHECK) })
    }

    @Test
    fun `a finished execution of another job is not counted`() {
        seedJob(ScheduledJobType.UPDATE_CHECK)
        val backup = seedJob(ScheduledJobType.BACKUP)
        seedFinished(backup, at(0))

        assertEquals(0, write { executions.countRunningExcludingType(ScheduledJobType.UPDATE_CHECK) })
    }

    @Test
    fun `with no job of the excluded type every running execution counts`() {
        val backup = seedJob(ScheduledJobType.BACKUP)
        val reversal = seedJob(ScheduledJobType.REVERSAL_SWEEP)
        write {
            executions.insertRunning(backup, TriggerSource.SCHEDULED, at(0))
            executions.insertRunning(reversal, TriggerSource.MANUAL, at(0))
        }

        assertEquals(2, write { executions.countRunningExcludingType(ScheduledJobType.UPDATE_CHECK) })
    }

    @Test
    fun `markOrphanRunningAsFailed fails only RUNNING executions and counts them`() {
        val jobId = seedJob()
        val finished = seedFinished(jobId, at(0))
        val orphanA = write { executions.insertRunning(jobId, TriggerSource.SCHEDULED, at(1)) }
        val orphanB = write { executions.insertRunning(jobId, TriggerSource.MANUAL, at(2)) }

        val count = write { executions.markOrphanRunningAsFailed("interrupted by server restart") }

        assertEquals(2, count)
        val byId = all(jobId).associateBy { it.id }
        listOf(orphanA, orphanB).forEach { orphan ->
            val row = byId.getValue(orphan.id)
            assertEquals(JobStatus.FAILED, row.status)
            assertEquals(now, row.finishedAt)
            assertEquals("interrupted by server restart", row.errorMessage)
        }
        val untouched = byId.getValue(finished)
        assertEquals(JobStatus.SUCCESS, untouched.status)
        assertEquals(at(0).plusSeconds(5), untouched.finishedAt)
        assertNull(untouched.errorMessage)
        assertEquals(0, write { executions.markOrphanRunningAsFailed("again") })
    }

    @Test
    fun `recentForJob returns that job's newest executions first, up to the limit`() {
        val jobId = seedJob(ScheduledJobType.BACKUP)
        val other = seedJob(ScheduledJobType.UPDATE_CHECK)
        val ids = (0 until 5).map { seedFinished(jobId, at(it)) }
        seedFinished(other, at(10))

        val recent = write { executions.recentForJob(jobId, 3) }

        assertEquals(listOf(ids[4], ids[3], ids[2]), recent.map { it.id })
    }

    @Test
    fun `pageForJob pages newest first`() {
        val jobId = seedJob()
        val ids = (0 until 5).map { seedFinished(jobId, at(it)) }

        assertEquals(listOf(ids[4], ids[3]), write { executions.pageForJob(jobId, 2, 0) }.map { it.id })
        assertEquals(listOf(ids[2], ids[1]), write { executions.pageForJob(jobId, 2, 2) }.map { it.id })
        assertEquals(listOf(ids[0]), write { executions.pageForJob(jobId, 2, 4) }.map { it.id })
        assertEquals(emptyList(), write { executions.pageForJob(jobId, 2, 6) })
    }

    @Test
    fun `countForJob counts only that job's executions`() {
        val jobId = seedJob(ScheduledJobType.BACKUP)
        val other = seedJob(ScheduledJobType.UPDATE_CHECK)
        repeat(3) { seedFinished(jobId, at(it)) }
        seedFinished(other, at(0))

        assertEquals(3L, write { executions.countForJob(jobId) })
        assertEquals(0L, write { executions.countForJob(UUID.randomUUID()) })
    }

    @Test
    fun `pruneExceeding keeps the newest N of that job and reports how many it deleted`() {
        val jobId = seedJob(ScheduledJobType.BACKUP)
        val other = seedJob(ScheduledJobType.UPDATE_CHECK)
        val ids = (0 until 5).map { seedFinished(jobId, at(it)) }
        val otherIds = (0 until 3).map { seedFinished(other, at(it)) }

        val deleted = write { executions.pruneExceeding(jobId, 2) }

        assertEquals(3, deleted)
        assertEquals(listOf(ids[4], ids[3]), all(jobId).map { it.id })
        assertEquals(otherIds.reversed(), all(other).map { it.id }, "another job's history is untouched")
        assertEquals(0, write { executions.pruneExceeding(jobId, 2) })
    }

    /** Today's mapping is `JobStatus.valueOf`: a value no enum constant carries throws. */
    @Test
    fun `an unknown stored status fails the read with IllegalArgumentException`() {
        val jobId = seedJob()
        val running = write { executions.insertRunning(jobId, TriggerSource.SCHEDULED, at(0)) }
        write {
            engine.driver.execute(null, "UPDATE job_executions SET status = 'NOT_A_STATUS' WHERE id = ?", 1) {
                bindString(0, running.id.toString())
            }
        }

        assertFailsWith<IllegalArgumentException> { write { executions.recentForJob(jobId, 10) } }
    }
}
