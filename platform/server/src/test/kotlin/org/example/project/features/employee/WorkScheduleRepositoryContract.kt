package org.example.project.features.employee

import kotlinx.coroutines.runBlocking
import org.example.project.db.DatabaseEngine
import org.example.project.db.insertEmployee
import org.example.project.features.employee.data.repository.WorkScheduleRepositoryImpl
import org.example.project.features.employee.domain.repository.WorkScheduleRepository
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import java.util.UUID
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

/** Behaviour [WorkScheduleRepositoryImpl] must show on every engine; each call runs in the engine's write transaction. */
abstract class WorkScheduleRepositoryContract {
    abstract fun newEngine(): DatabaseEngine

    /** Cleanup that must run once the engine is closed (deleting a database file). */
    protected open fun afterEngineClosed() = Unit

    protected lateinit var engine: DatabaseEngine
    protected lateinit var repository: WorkScheduleRepository

    @BeforeEach
    fun setUpContract() {
        engine = newEngine()
        repository = WorkScheduleRepositoryImpl(engine)
    }

    @AfterEach
    fun closeEngine() {
        engine.close()
        afterEngineClosed()
    }

    private fun <T> write(block: () -> T): T = runBlocking { engine.transactor.run(write = true, block = block) }

    private fun seedEmployee(): UUID {
        val id = UUID.randomUUID()
        write { insertEmployee(engine.driver, id, "u-$id", "n-${id.toString().take(8)}") }
        return id
    }

    private fun add(
        employee: UUID,
        day: Int,
        start: String,
        end: String = "18:00",
        breakMinutes: Int = 30,
    ) = write { repository.create(employee, day, start, end, breakMinutes) }

    @Test
    fun `create round-trips every field`() {
        val employee = seedEmployee()
        val created = add(employee, 2, "09:00", "17:30", 45)
        val found = write { repository.findByEmployeeId(employee) }.single()
        // Timestamps are stored at microsecond precision, so the row is compared apart from them.
        assertEquals(created.copy(createdAt = found.createdAt, updatedAt = found.updatedAt), found)
        assertEquals(employee, found.employeeId)
        assertEquals(2, found.dayOfWeek)
        assertEquals("09:00", found.startTime)
        assertEquals("17:30", found.endTime)
        assertEquals(45, found.breakDuration)
        assertEquals(found.createdAt, found.updatedAt)
    }

    @Test
    fun `break duration zero is kept as given`() {
        val employee = seedEmployee()
        add(employee, 1, "08:00", breakMinutes = 0)
        assertEquals(0, write { repository.findByEmployeeId(employee) }.single().breakDuration)
    }

    @Test
    fun `findByEmployeeId orders by day then start time`() {
        val employee = seedEmployee()
        add(employee, 3, "13:00")
        add(employee, 1, "13:00")
        add(employee, 1, "08:00")
        val order = write { repository.findByEmployeeId(employee) }.map { it.dayOfWeek to it.startTime }
        assertEquals(listOf(1 to "08:00", 1 to "13:00", 3 to "13:00"), order)
    }

    @Test
    fun `findByEmployeeIdAndDay returns that day ordered by start time`() {
        val employee = seedEmployee()
        add(employee, 1, "13:00")
        add(employee, 1, "08:00")
        add(employee, 3, "09:00")
        val found = write { repository.findByEmployeeIdAndDay(employee, 1) }
        assertEquals(listOf("08:00", "13:00"), found.map { it.startTime })
    }

    @Test
    fun `deleteByEmployeeIdAndDay removes only that day`() {
        val employee = seedEmployee()
        add(employee, 1, "08:00")
        add(employee, 2, "08:00")
        write { repository.deleteByEmployeeIdAndDay(employee, 1) }
        assertEquals(listOf(2), write { repository.findByEmployeeId(employee) }.map { it.dayOfWeek })
    }

    @Test
    fun `deleteAllByEmployeeId leaves other employees untouched`() {
        val first = seedEmployee()
        val second = seedEmployee()
        add(first, 1, "08:00")
        add(first, 2, "08:00")
        add(second, 1, "08:00")
        write { repository.deleteAllByEmployeeId(first) }
        assertTrue(write { repository.findByEmployeeId(first) }.isEmpty())
        assertEquals(1, write { repository.findByEmployeeId(second) }.size)
    }

    @Test
    fun `create for an unknown employee throws NoSuchElementException`() {
        val unknown = UUID.randomUUID()
        val error = assertFailsWith<NoSuchElementException> { add(unknown, 1, "08:00") }
        assertEquals("Employee not found: $unknown", error.message)
    }
}
