package org.example.project.features.scheduler

import kotlinx.coroutines.runBlocking
import org.example.project.core.domain.enums.scheduler.JobFrequency
import org.example.project.core.domain.enums.scheduler.JobStatus
import org.example.project.core.domain.enums.scheduler.ScheduledJobType
import org.example.project.db.DatabaseEngine
import org.example.project.features.scheduler.data.repository.ScheduledJobRepositoryImpl
import org.example.project.features.scheduler.domain.models.ScheduledJob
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
 * Behaviour [ScheduledJobRepositoryImpl] must show on every engine. Subclasses supply a fresh, empty
 * database with the platform schema per test through [newEngine]. Every call runs inside the engine's own
 * write transaction, as the services run it.
 */
abstract class ScheduledJobRepositoryContract {
    abstract fun newEngine(): DatabaseEngine

    /** Cleanup that must run once the engine is closed (deleting a database file). */
    protected open fun afterEngineClosed() = Unit

    protected lateinit var engine: DatabaseEngine
    private lateinit var repository: ScheduledJobRepository

    /** The repository's clock: fixed, so the `updated_at` stamps are predictable. */
    private val now: Instant = Instant.parse("2026-11-04T08:00:00.123Z")

    @BeforeEach
    fun setUpContract() {
        engine = newEngine()
        repository = ScheduledJobRepositoryImpl(engine) { now }
    }

    @AfterEach
    fun closeEngine() {
        engine.close()
        afterEngineClosed()
    }

    private fun <T> write(block: () -> T): T = runBlocking { engine.transactor.run(write = true, block = block) }

    private fun job(
        type: ScheduledJobType = ScheduledJobType.BACKUP,
        name: String = "Auto Backup",
        enabled: Boolean = true,
        nextRunAt: Instant = Instant.parse("2026-11-05T02:00:00Z"),
        createdAt: Instant = Instant.parse("2026-11-01T10:00:00.456Z"),
    ) = ScheduledJob(
        id = UUID.randomUUID(),
        name = name,
        type = type,
        enabled = enabled,
        frequency = JobFrequency.WEEKLY,
        timeOfDay = "03:00",
        dayOfWeek = 1,
        dayOfMonth = null,
        parametersJson = """{"retentionCount":7}""",
        timezone = "Europe/Berlin",
        nextRunAt = nextRunAt,
        lastRunAt = null,
        lastStatus = null,
        createdAt = createdAt,
        updatedAt = createdAt,
    )

    @Test
    fun `a created job reads back field for field`() {
        val created =
            job().copy(
                dayOfMonth = 15,
                lastRunAt = Instant.parse("2026-11-04T02:00:00.789Z"),
                lastStatus = JobStatus.SUCCESS,
            )

        val returned = write { repository.create(created) }

        assertEquals(created, returned)
        assertEquals(created, write { repository.findById(created.id) })
    }

    @Test
    fun `an unknown id finds nothing`() {
        assertNull(write { repository.findById(UUID.randomUUID()) })
    }

    @Test
    fun `findAll lists the jobs oldest first`() {
        val newer = job(type = ScheduledJobType.BACKUP, createdAt = Instant.parse("2026-11-03T00:00:00Z"))
        val older = job(type = ScheduledJobType.UPDATE_CHECK, createdAt = Instant.parse("2026-11-01T00:00:00Z"))
        write {
            repository.create(newer)
            repository.create(older)
        }

        assertEquals(listOf(older.id, newer.id), write { repository.findAll() }.map { it.id })
    }

    @Test
    fun `findByType finds the job of that type and nothing for another`() {
        val backup = job(type = ScheduledJobType.BACKUP)
        write {
            repository.create(backup)
            repository.create(job(type = ScheduledJobType.UPDATE_CHECK, name = "Update Check"))
        }

        assertEquals(backup, write { repository.findByType(ScheduledJobType.BACKUP) })
        assertNull(write { repository.findByType(ScheduledJobType.REVERSAL_SWEEP) })
    }

    @Test
    fun `findDue returns enabled jobs whose next run is now or earlier, earliest first`() {
        val dueNow = Instant.parse("2026-11-04T08:00:00Z")
        val boundary = job(type = ScheduledJobType.BACKUP, nextRunAt = dueNow)
        val overdue = job(type = ScheduledJobType.UPDATE_CHECK, nextRunAt = dueNow.minusSeconds(3600))
        val future = job(type = ScheduledJobType.REVERSAL_SWEEP, nextRunAt = dueNow.plusMillis(1))
        val disabled = job(type = ScheduledJobType.CONTRACT_INSTALMENTS, enabled = false, nextRunAt = dueNow.minusSeconds(60))
        write { listOf(boundary, overdue, future, disabled).forEach { repository.create(it) } }

        val due = write { repository.findDue(dueNow) }

        assertEquals(listOf(overdue.id, boundary.id), due.map { it.id }, "next_run_at == now is due")
    }

    @Test
    fun `update replaces the fields and stamps updated_at from the clock`() {
        val original = write { repository.create(job()) }
        val changed =
            original.copy(
                name = "Renamed",
                type = ScheduledJobType.DATEV_AUTO_EXPORT,
                enabled = false,
                frequency = JobFrequency.MONTHLY,
                timeOfDay = "04:30",
                dayOfWeek = null,
                dayOfMonth = 1,
                parametersJson = "{}",
                timezone = "UTC",
                nextRunAt = Instant.parse("2026-12-01T03:30:00Z"),
                lastRunAt = Instant.parse("2026-11-01T03:30:00Z"),
                lastStatus = JobStatus.FAILED,
                updatedAt = Instant.parse("2000-01-01T00:00:00Z"),
            )

        val returned = write { repository.update(changed) }

        val expected = changed.copy(updatedAt = now)
        assertEquals(expected, returned)
        assertEquals(expected, write { repository.findById(original.id) })
    }

    @Test
    fun `update of an unknown job fails`() {
        assertFailsWith<NoSuchElementException> { write { repository.update(job()) } }
    }

    @Test
    fun `delete removes the job and reports whether there was one`() {
        val created = write { repository.create(job()) }

        assertTrue(write { repository.delete(created.id) })
        assertNull(write { repository.findById(created.id) })
        assertFalse(write { repository.delete(created.id) })
    }

    @Test
    fun `updateScheduleState moves the schedule and keeps last run fields it is not given`() {
        val created = write { repository.create(job()) }
        val next = Instant.parse("2026-11-06T02:00:00Z")
        val ran = Instant.parse("2026-11-05T02:00:01Z")

        write { repository.updateScheduleState(created.id, next, ran, JobStatus.SUCCESS.name) }
        val afterRun = write { repository.findById(created.id) }!!
        assertEquals(next, afterRun.nextRunAt)
        assertEquals(ran, afterRun.lastRunAt)
        assertEquals(JobStatus.SUCCESS, afterRun.lastStatus)
        assertEquals(now, afterRun.updatedAt)

        val later = Instant.parse("2026-11-07T02:00:00Z")
        write { repository.updateScheduleState(created.id, later, null, null) }
        val afterMove = write { repository.findById(created.id) }!!
        assertEquals(later, afterMove.nextRunAt)
        assertEquals(ran, afterMove.lastRunAt, "a null lastRunAt leaves the stored one")
        assertEquals(JobStatus.SUCCESS, afterMove.lastStatus, "a null lastStatus leaves the stored one")
    }

    @Test
    fun `updateScheduleState of an unknown job fails`() {
        assertFailsWith<NoSuchElementException> {
            write { repository.updateScheduleState(UUID.randomUUID(), now, null, null) }
        }
    }

    @Test
    fun `recordLastRun records the outcome without touching next_run_at`() {
        val created = write { repository.create(job()) }
        val ran = Instant.parse("2026-11-04T07:59:00Z")

        write { repository.recordLastRun(created.id, ran, JobStatus.FAILED.name) }

        val after = write { repository.findById(created.id) }!!
        assertEquals(created.nextRunAt, after.nextRunAt)
        assertEquals(ran, after.lastRunAt)
        assertEquals(JobStatus.FAILED, after.lastStatus)
        assertEquals(now, after.updatedAt)
    }

    @Test
    fun `recordLastRun of an unknown job fails`() {
        assertFailsWith<NoSuchElementException> {
            write { repository.recordLastRun(UUID.randomUUID(), now, JobStatus.SUCCESS.name) }
        }
    }

    /** Today's mapping is `ScheduledJobType.valueOf`: a value no enum constant carries throws. */
    @Test
    fun `an unknown stored type fails the read with IllegalArgumentException`() {
        val created = write { repository.create(job()) }
        write {
            engine.driver.execute(null, "UPDATE scheduled_jobs SET \"type\" = 'NOT_A_TYPE' WHERE id = ?", 1) {
                bindString(0, created.id.toString())
            }
        }

        assertFailsWith<IllegalArgumentException> { write { repository.findById(created.id) } }
        assertFailsWith<IllegalArgumentException> { write { repository.findAll() } }
    }
}
