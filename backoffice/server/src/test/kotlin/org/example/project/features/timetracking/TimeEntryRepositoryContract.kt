package org.example.project.features.timetracking

import kotlinx.coroutines.runBlocking
import kotlinx.datetime.LocalDate
import kotlinx.datetime.LocalDateTime
import org.example.project.core.domain.enums.timetracking.TimeEntryStatus
import org.example.project.db.DatabaseEngine
import org.example.project.db.DbErrorKind
import org.example.project.features.timetracking.data.repository.TimeBreakRepositoryImpl
import org.example.project.features.timetracking.data.repository.TimeEntryRepositoryImpl
import org.example.project.features.timetracking.domain.models.TimeEntryRecord
import org.example.project.features.timetracking.domain.repository.TimeEntryRepository
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import java.util.UUID
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Behaviour [TimeEntryRepositoryImpl] must show on every engine. Subclasses supply a fresh, empty database
 * with the backoffice schema per test through [newEngine]. Every call runs inside the engine's own write
 * transaction, as the services run it. Pins Review Focus 3 (month boundaries) and 5 (timestamps
 * round-trip and order as time).
 */
abstract class TimeEntryRepositoryContract {
    abstract fun newEngine(): DatabaseEngine

    /** Cleanup that must run once the engine is closed (deleting a database file). */
    protected open fun afterEngineClosed() = Unit

    protected lateinit var engine: DatabaseEngine
    protected lateinit var repository: TimeEntryRepository
    private lateinit var employee: UUID
    private lateinit var costCenter: UUID

    @BeforeEach
    fun setUpContract() {
        engine = newEngine()
        repository = TimeEntryRepositoryImpl(engine)
        employee = write { TimeTrackingStubRows.employee(engine) }
        costCenter = write { TimeTrackingStubRows.costCenter(engine) }
    }

    @AfterEach
    fun closeEngine() {
        engine.close()
        afterEngineClosed()
    }

    protected fun <T> write(block: () -> T): T = runBlocking { engine.transactor.run(write = true, block = block) }

    private fun entry(
        date: String,
        clockIn: String = "${date}T08:00",
        employeeId: UUID = employee,
        clockOut: String? = null,
    ): TimeEntryRecord =
        write {
            repository.create(
                employeeId = employeeId,
                date = LocalDate.parse(date),
                clockIn = LocalDateTime.parse(clockIn),
                manualEntry = false,
                costCenterId = null,
                comment = null,
                clockOut = clockOut?.let { LocalDateTime.parse(it) },
            )
        }

    @Test
    fun `create then findById returns every field`() {
        val created =
            write {
                repository.create(
                    employeeId = employee,
                    date = LocalDate(2026, 3, 1),
                    clockIn = LocalDateTime(2026, 3, 1, 8, 0),
                    manualEntry = true,
                    costCenterId = costCenter,
                    comment = "Inventur",
                    clockOut = LocalDateTime(2026, 3, 1, 16, 30, 15),
                )
            }
        val found = assertNotNull(write { repository.findById(created.id) })

        assertEquals(created, found)
        assertEquals(employee, found.employeeId)
        assertEquals(LocalDate(2026, 3, 1), found.date)
        assertEquals(LocalDateTime(2026, 3, 1, 8, 0), found.clockIn)
        assertEquals(LocalDateTime(2026, 3, 1, 16, 30, 15), found.clockOut)
        assertTrue(found.manualEntry)
        assertEquals(costCenter, found.costCenterId)
        assertEquals("Inventur", found.comment)
        assertEquals(TimeEntryStatus.DRAFT, found.status)
        assertEquals(found.createdAt, found.updatedAt)
    }

    @Test
    fun `an open live entry stores its nulls`() {
        val created = entry("2026-03-02")
        val found = assertNotNull(write { repository.findById(created.id) })

        assertNull(found.clockOut)
        assertNull(found.costCenterId)
        assertNull(found.comment)
        assertFalse(found.manualEntry)
        assertNull(write { repository.findById(UUID.randomUUID()) })
    }

    @Test
    fun `a month holds its first and last day and not the first of the next`() {
        val first = entry("2026-02-01")
        val last = entry("2026-02-28")
        entry("2026-03-01")
        entry("2026-01-31")

        assertEquals(listOf(first.id, last.id), write { repository.findByEmployeeAndMonth(employee, 2026, 2) }.map { it.id })
        assertEquals(listOf(first.id, last.id), write { repository.findByMonth(2026, 2) }.map { it.id })
    }

    @Test
    fun `December runs to the 31st and January of the next year is not in it`() {
        val newYearsEve = entry("2026-12-31")
        val newYear = entry("2027-01-01")

        assertEquals(listOf(newYearsEve.id), write { repository.findByEmployeeAndMonth(employee, 2026, 12) }.map { it.id })
        assertEquals(listOf(newYearsEve.id), write { repository.findByMonth(2026, 12) }.map { it.id })
        assertEquals(listOf(newYear.id), write { repository.findByMonth(2027, 1) }.map { it.id })
    }

    @Test
    fun `month lists are per employee and ordered by date, then clock-in`() {
        val other = write { TimeTrackingStubRows.employee(engine) }
        val late = entry("2026-03-05", "2026-03-05T10:00")
        val early = entry("2026-03-05", "2026-03-05T09:30:15")
        val before = entry("2026-03-04", "2026-03-04T23:00")
        val foreign = entry("2026-03-05", "2026-03-05T07:00", employeeId = other)

        assertEquals(listOf(before.id, early.id, late.id), write { repository.findByEmployeeAndMonth(employee, 2026, 3) }.map { it.id })
        assertEquals(listOf(before.id, foreign.id, early.id, late.id), write { repository.findByMonth(2026, 3) }.map { it.id })
    }

    @Test
    fun `timestamps round-trip at second precision`() {
        val created = entry("2026-03-01", "2026-03-01T08:00", clockOut = "2026-03-01T09:30:15")
        val found = assertNotNull(write { repository.findById(created.id) })

        assertEquals(LocalDateTime(2026, 3, 1, 8, 0), found.clockIn)
        assertEquals(LocalDateTime(2026, 3, 1, 9, 30, 15), found.clockOut)
    }

    @Test
    fun `the active entry is the open one, latest clock-in first`() {
        val other = write { TimeTrackingStubRows.employee(engine) }
        entry("2026-03-01", clockOut = "2026-03-01T16:00")
        assertNull(write { repository.findActiveByEmployeeId(employee) })

        val older = entry("2026-03-02", "2026-03-02T08:00")
        val newer = entry("2026-03-02", "2026-03-02T10:00")
        val foreign = entry("2026-03-02", "2026-03-02T09:00", employeeId = other)

        assertEquals(newer.id, write { repository.findActiveByEmployeeId(employee) }?.id)
        assertEquals(foreign.id, write { repository.findActiveByEmployeeId(other) }?.id)
        assertEquals(listOf(older.id, foreign.id, newer.id), write { repository.findAllActive() }.map { it.id })
    }

    @Test
    fun `an update with only the comment changes only it and updated_at`() {
        val created =
            write {
                repository.create(employee, LocalDate(2026, 3, 3), LocalDateTime(2026, 3, 3, 8, 0), true, costCenter, "alt", LocalDateTime(2026, 3, 3, 12, 0))
            }

        val updated = assertNotNull(write { repository.update(created.id, null, null, null, "neu") })

        assertEquals(created.copy(comment = "neu", updatedAt = updated.updatedAt), updated)
        assertTrue(updated.updatedAt >= created.updatedAt)
        assertEquals(updated, write { repository.findById(created.id) })
    }

    @Test
    fun `an update can change every column it takes`() {
        val created = entry("2026-03-03")

        val updated =
            assertNotNull(
                write {
                    repository.update(created.id, LocalDateTime(2026, 3, 3, 7, 0), LocalDateTime(2026, 3, 3, 15, 0), costCenter, "x")
                },
            )

        assertEquals(LocalDateTime(2026, 3, 3, 7, 0), updated.clockIn)
        assertEquals(LocalDateTime(2026, 3, 3, 15, 0), updated.clockOut)
        assertEquals(costCenter, updated.costCenterId)
        assertEquals("x", updated.comment)
        assertNull(write { repository.update(UUID.randomUUID(), null, null, null, "x") })
    }

    @Test
    fun `updateComment and updateClockOut write their column`() {
        val created = entry("2026-03-03")

        assertTrue(write { repository.updateComment(created.id, "Feierabend") })
        assertFalse(write { repository.updateComment(UUID.randomUUID(), "x") })
        val out = assertNotNull(write { repository.updateClockOut(created.id, LocalDateTime(2026, 3, 3, 17, 0)) })

        assertEquals("Feierabend", out.comment)
        assertEquals(LocalDateTime(2026, 3, 3, 17, 0), out.clockOut)
        assertNull(write { repository.updateClockOut(UUID.randomUUID(), LocalDateTime(2026, 3, 3, 17, 0)) })
    }

    @Test
    fun `updateStatusByEmployeeAndMonth counts and touches only that employee and month`() {
        val other = write { TimeTrackingStubRows.employee(engine) }
        val a = entry("2026-03-01")
        val b = entry("2026-03-31")
        val nextMonth = entry("2026-04-01")
        val foreign = entry("2026-03-15", employeeId = other)

        assertEquals(2, write { repository.updateStatusByEmployeeAndMonth(employee, 2026, 3, TimeEntryStatus.SUBMITTED) })

        val status = { id: UUID -> write { repository.findById(id) }?.status }
        assertEquals(TimeEntryStatus.SUBMITTED, status(a.id))
        assertEquals(TimeEntryStatus.SUBMITTED, status(b.id))
        assertEquals(TimeEntryStatus.DRAFT, status(nextMonth.id))
        assertEquals(TimeEntryStatus.DRAFT, status(foreign.id))
        assertEquals(0, write { repository.updateStatusByEmployeeAndMonth(employee, 2026, 5, TimeEntryStatus.APPROVED) })
    }

    @Test
    fun `updateStatus sets one entry`() {
        val created = entry("2026-03-01")

        assertEquals(TimeEntryStatus.APPROVED, write { repository.updateStatus(created.id, TimeEntryStatus.APPROVED) }?.status)
        assertNull(write { repository.updateStatus(UUID.randomUUID(), TimeEntryStatus.APPROVED) })
    }

    @Test
    fun `delete removes the entry, an unknown id is false`() {
        val created = entry("2026-03-01")

        assertTrue(write { repository.delete(created.id) })
        assertNull(write { repository.findById(created.id) })
        assertFalse(write { repository.delete(created.id) })
        assertFalse(write { repository.delete(UUID.randomUUID()) })
    }

    @Test
    fun `deleting an entry that has a break is refused by the foreign key`() {
        val created = entry("2026-03-01")
        write { TimeBreakRepositoryImpl(engine).create(created.id, LocalDateTime(2026, 3, 1, 9, 0)) }

        val failure = assertFailsWith<Throwable> { write { repository.delete(created.id) } }

        assertEquals(DbErrorKind.FOREIGN_KEY_VIOLATION, engine.errors.kindOf(failure))
        assertNotNull(write { repository.findById(created.id) })
    }
}
