package org.example.project.features.timetracking

import kotlinx.coroutines.runBlocking
import org.example.project.db.DatabaseEngine
import org.example.project.db.DbErrorKind
import org.example.project.features.timetracking.data.repository.WageTypeRepositoryImpl
import org.example.project.features.timetracking.domain.repository.WageTypeRepository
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
 * Behaviour [WageTypeRepositoryImpl] must show on every engine. Subclasses supply a fresh, empty database
 * with the backoffice schema per test through [newEngine]. Every call runs inside the engine's own write
 * transaction, as the services run it.
 */
abstract class WageTypeRepositoryContract {
    abstract fun newEngine(): DatabaseEngine

    /** Cleanup that must run once the engine is closed (deleting a database file). */
    protected open fun afterEngineClosed() = Unit

    protected lateinit var engine: DatabaseEngine
    protected lateinit var repository: WageTypeRepository

    @BeforeEach
    fun setUpContract() {
        engine = newEngine()
        repository = WageTypeRepositoryImpl(engine)
    }

    @AfterEach
    fun closeEngine() {
        engine.close()
        afterEngineClosed()
    }

    protected fun <T> write(block: () -> T): T = runBlocking { engine.transactor.run(write = true, block = block) }

    @Test
    fun `create then findById returns every field`() {
        val created = write { repository.create(200, "Normal", "Regular hours", true) }
        val found = write { repository.findById(created.id) }

        assertNotNull(found)
        assertEquals(created, found)
        assertEquals(200, found.code)
        assertEquals("Normal", found.name)
        assertEquals("Regular hours", found.description)
        assertTrue(found.isDefault)
    }

    @Test
    fun `a null description and a false default are stored as such`() {
        val created = write { repository.create(300, "Night", null, false) }
        val found = assertNotNull(write { repository.findById(created.id) })

        assertNull(found.description)
        assertFalse(found.isDefault)
    }

    @Test
    fun `findAll is ordered by code`() {
        write {
            repository.create(300, "C", null, false)
            repository.create(100, "A", null, false)
            repository.create(200, "B", null, false)
        }

        assertEquals(listOf(100, 200, 300), write { repository.findAll() }.map { it.code })
    }

    @Test
    fun `findByCode finds the wage type or null`() {
        val created = write { repository.create(210, "Overtime", null, false) }

        assertEquals(created, write { repository.findByCode(210) })
        assertNull(write { repository.findByCode(999) })
    }

    @Test
    fun `findDefault returns the lowest code among several defaults`() {
        write {
            repository.create(500, "Late", null, true)
            repository.create(100, "Early", null, true)
            repository.create(50, "Not default", null, false)
        }

        assertEquals(100, write { repository.findDefault() }?.code)
    }

    @Test
    fun `findDefault is null when no wage type is default`() {
        write { repository.create(100, "A", null, false) }

        assertNull(write { repository.findDefault() })
    }

    @Test
    fun `a duplicate code is a unique violation`() {
        write { repository.create(100, "A", null, false) }

        val failure = assertFailsWith<Throwable> { write { repository.create(100, "B", null, false) } }
        assertEquals(DbErrorKind.UNIQUE_VIOLATION, engine.errors.kindOf(failure))
    }

    @Test
    fun `a partial update changes only the given column`() {
        val created = write { repository.create(100, "Old", "Desc", true) }

        val updated = write { repository.update(created.id, null, "New", null, null) }

        assertEquals(created.copy(name = "New"), updated)
        assertEquals(updated, write { repository.findById(created.id) })
    }

    @Test
    fun `an update can change every column`() {
        val created = write { repository.create(100, "Old", "Desc", false) }

        val updated = write { repository.update(created.id, 150, "New", "Other", true) }

        assertEquals(created.copy(code = 150, name = "New", description = "Other", isDefault = true), updated)
    }

    @Test
    fun `updating an unknown id returns null`() {
        assertNull(write { repository.update(UUID.randomUUID(), null, "X", null, null) })
    }

    @Test
    fun `delete removes the wage type, an unknown id is false`() {
        val created = write { repository.create(100, "A", null, false) }

        assertTrue(write { repository.delete(created.id) })
        assertNull(write { repository.findById(created.id) })
        assertFalse(write { repository.delete(created.id) })
        assertFalse(write { repository.delete(UUID.randomUUID()) })
    }
}
