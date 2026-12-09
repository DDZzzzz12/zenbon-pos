package org.example.project.features.timetracking

import kotlinx.coroutines.runBlocking
import org.example.project.db.DatabaseEngine
import org.example.project.db.DbErrorKind
import org.example.project.features.timetracking.data.repository.CostCenterRepositoryImpl
import org.example.project.features.timetracking.domain.repository.CostCenterRepository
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

/** Behaviour [CostCenterRepositoryImpl] must show on every engine; each call runs in the engine's write transaction. */
abstract class CostCenterRepositoryContract {
    abstract fun newEngine(): DatabaseEngine

    /** Cleanup that must run once the engine is closed (deleting a database file). */
    protected open fun afterEngineClosed() = Unit

    protected lateinit var engine: DatabaseEngine
    protected lateinit var repository: CostCenterRepository

    @BeforeEach
    fun setUpContract() {
        engine = newEngine()
        repository = CostCenterRepositoryImpl(engine)
    }

    @AfterEach
    fun closeEngine() {
        engine.close()
        afterEngineClosed()
    }

    private fun <T> write(block: () -> T): T = runBlocking { engine.transactor.run(write = true, block = block) }

    private fun add(
        code: String,
        name: String = "Name $code",
        active: Boolean = true,
    ) = write { repository.create(code, name, active) }

    @Test
    fun `create round-trips through findById and findByCode`() {
        val created = add("K100", "Kitchen", true)
        assertEquals("K100", created.code)
        assertEquals("Kitchen", created.name)
        assertTrue(created.isActive)
        assertEquals(created, write { repository.findById(created.id) })
        assertEquals(created, write { repository.findByCode("K100") })
    }

    @Test
    fun `an inactive center is stored as inactive`() {
        val created = add("OLD", active = false)
        assertFalse(assertNotNull(write { repository.findById(created.id) }).isActive)
    }

    @Test
    fun `findByCode is case sensitive and unknown lookups return null`() {
        add("ABC")
        assertNull(write { repository.findByCode("abc") })
        assertNull(write { repository.findById(UUID.randomUUID()) })
    }

    @Test
    fun `a duplicate code is a unique violation`() {
        add("DUP")
        val failure = assertFailsWith<Throwable> { add("DUP", "Other") }
        assertEquals(DbErrorKind.UNIQUE_VIOLATION, engine.errors.kindOf(failure))
    }

    @Test
    fun `findAll excludes inactive rows by default and orders by code`() {
        add("C")
        add("A")
        add("B", active = false)
        assertEquals(listOf("A", "C"), write { repository.findAll() }.map { it.code })
        assertEquals(listOf("A", "B", "C"), write { repository.findAll(true) }.map { it.code })
        assertEquals(listOf("A", "C"), write { repository.findAll(false) }.map { it.code })
    }

    @Test
    fun `a partial update changes only the given field`() {
        val created = add("U1", "Before", true)
        val renamed = write { repository.update(created.id, null, "After", null) }
        assertEquals(created.copy(name = "After"), renamed)
        val deactivated = write { repository.update(created.id, null, null, false) }
        assertEquals(created.copy(name = "After", isActive = false), deactivated)
        val recoded = write { repository.update(created.id, "U2", null, null) }
        assertEquals(created.copy(code = "U2", name = "After", isActive = false), recoded)
        assertEquals(recoded, write { repository.findById(created.id) })
    }

    @Test
    fun `update of an unknown id returns null`() {
        assertNull(write { repository.update(UUID.randomUUID(), "X", "Y", true) })
    }

    @Test
    fun `update to a taken code is a unique violation`() {
        add("T1")
        val second = add("T2")
        val failure = assertFailsWith<Throwable> { write { repository.update(second.id, "T1", null, null) } }
        assertEquals(DbErrorKind.UNIQUE_VIOLATION, engine.errors.kindOf(failure))
    }

    @Test
    fun `delete removes the row and an unknown id returns false`() {
        val created = add("DEL")
        assertTrue(write { repository.delete(created.id) })
        assertNull(write { repository.findById(created.id) })
        assertFalse(write { repository.delete(UUID.randomUUID()) })
    }

    @Test
    fun `deleting a center an employee defaults to is a foreign key violation`() {
        val created = add("REF")
        val employee = UUID.randomUUID()
        write {
            org.example.project.db
                .insertEmployee(engine.driver, employee, "u-$employee", "n-${employee.toString().take(8)}")
            engine.driver.execute(null, "UPDATE employees SET default_cost_center_id = ? WHERE employee_id = ?", 2) {
                bindString(0, created.id.toString())
                bindString(1, employee.toString())
            }
        }
        val failure = assertFailsWith<Throwable> { write { repository.delete(created.id) } }
        assertEquals(DbErrorKind.FOREIGN_KEY_VIOLATION, engine.errors.kindOf(failure))
        assertNotNull(write { repository.findById(created.id) })
    }
}
