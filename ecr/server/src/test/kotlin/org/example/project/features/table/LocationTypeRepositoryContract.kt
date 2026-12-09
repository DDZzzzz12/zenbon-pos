package org.example.project.features.table

import kotlinx.coroutines.runBlocking
import kotlinx.datetime.LocalDateTime
import org.example.project.db.DatabaseEngine
import org.example.project.db.DbErrorKind
import org.example.project.db.EcrTestSeeds
import org.example.project.features.table.data.repository.LocationTypeRepositoryImpl
import org.example.project.features.table.domain.models.LocationTypeChange
import org.example.project.features.table.domain.models.LocationTypeRecord
import org.example.project.features.table.domain.models.NewLocationType
import org.example.project.features.table.domain.repository.LocationTypeRepository
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Behaviour [LocationTypeRepositoryImpl] must show on every engine; each call runs in the engine's write transaction. */
abstract class LocationTypeRepositoryContract {
    abstract fun newEngine(): DatabaseEngine

    /** Cleanup that must run once the engine is closed (deleting a database file). */
    protected open fun afterEngineClosed() = Unit

    protected lateinit var engine: DatabaseEngine
    private lateinit var repository: LocationTypeRepository

    /** The repository's clock; tests move it to tell writes apart. */
    private var clock = LocalDateTime(2030, 1, 1, 10, 0, 0, 0)

    @BeforeEach
    fun setUpContract() {
        engine = newEngine()
        clock = LocalDateTime(2030, 1, 1, 10, 0, 0, 0)
        repository = LocationTypeRepositoryImpl(engine) { clock }
    }

    @AfterEach
    fun closeEngine() {
        engine.close()
        afterEngineClosed()
    }

    private fun <T> write(block: () -> T): T = runBlocking { engine.transactor.run(write = true, block = block) }

    private fun at(hour: Int) {
        clock = LocalDateTime(2030, 1, 1, hour, 0, 0, 0)
    }

    private fun add(
        name: String,
        sortOrder: Int = 0,
        isSystem: Boolean = false,
    ): LocationTypeRecord = write { repository.create(NewLocationType(name, "$name EN", "$name ZH", false, true, sortOrder, isSystem)) }

    @Test
    fun `create defaults isSystem to false and stamps both timestamps at the clock`() {
        val created = write { repository.create(NewLocationType("Innen", "Indoor", "室内", isVirtual = false, isTakeaway = true, sortOrder = 3)) }
        assertEquals("Innen", created.name)
        assertEquals("Indoor", created.englishName)
        assertEquals("室内", created.chineseName)
        assertFalse(created.isVirtual)
        assertTrue(created.isTakeaway)
        assertEquals(3, created.sortOrder)
        assertFalse(created.isSystem)
        assertEquals(clock, created.createdAt)
        assertEquals(clock, created.updatedAt)
        assertEquals(created, write { repository.getById(created.id) })
    }

    @Test
    fun `create can mark the row as a system record`() {
        assertTrue(add("Sys", isSystem = true).isSystem)
    }

    @Test
    fun `getAll orders by sort order then id`() {
        val late = add("Late", sortOrder = 9)
        val first = add("First", sortOrder = 1)
        val tie = add("Tie", sortOrder = 1)

        assertEquals(listOf(first.id, tie.id, late.id), write { repository.getAll() }.map { it.id })
    }

    @Test
    fun `getById of an unknown id is null`() {
        assertNull(write { repository.getById(9_999) })
    }

    @Test
    fun `partial update changes only the given column and updated_at`() {
        val created = add("Old", sortOrder = 2)
        at(12)
        val updated = assertNotNull(write { repository.update(created.id, LocationTypeChange(null, "New EN", null, null, null, null)) })

        assertEquals("Old", updated.name)
        assertEquals("New EN", updated.englishName)
        assertEquals(created.chineseName, updated.chineseName)
        assertEquals(created.isVirtual, updated.isVirtual)
        assertEquals(created.isTakeaway, updated.isTakeaway)
        assertEquals(2, updated.sortOrder)
        assertEquals(created.createdAt, updated.createdAt)
        assertEquals(LocalDateTime(2030, 1, 1, 12, 0, 0, 0), updated.updatedAt)
    }

    @Test
    fun `update can flip the flags and the sort order`() {
        val created = add("T")
        val updated = assertNotNull(write { repository.update(created.id, LocationTypeChange("N", "E", "C", true, false, 7)) })
        assertEquals(LocationTypeRecord(created.id, "N", "E", "C", true, false, 7, false, created.createdAt, clock), updated)
    }

    @Test
    fun `update of an unknown id is null`() {
        assertNull(write { repository.update(9_999, LocationTypeChange("X", null, null, null, null, null)) })
    }

    @Test
    fun `delete is true for a known id and false for an unknown one`() {
        val created = add("T")
        assertTrue(write { repository.delete(created.id) })
        assertNull(write { repository.getById(created.id) })
        assertFalse(write { repository.delete(created.id) })
    }

    @Test
    fun `counts of tables and room elements using a type`() {
        val used = add("Used")
        val other = add("Other")
        write {
            EcrTestSeeds.rTable(engine.driver, used.id)
            EcrTestSeeds.rTable(engine.driver, used.id)
            EcrTestSeeds.roomElement(engine.driver, used.id)
            EcrTestSeeds.rTable(engine.driver, other.id)
        }

        assertEquals(2L, write { repository.countTablesUsing(used.id) })
        assertEquals(1L, write { repository.countRoomElementsUsing(used.id) })
        assertEquals(1L, write { repository.countTablesUsing(other.id) })
        assertEquals(0L, write { repository.countRoomElementsUsing(other.id) })
        assertEquals(0L, write { repository.countTablesUsing(9_999) })
    }

    @Test
    fun `deleting a type a table still uses is a foreign key violation`() {
        val used = add("Used")
        write { EcrTestSeeds.rTable(engine.driver, used.id) }

        val failure = assertFailsWith<Throwable> { write { repository.delete(used.id) } }
        assertEquals(DbErrorKind.FOREIGN_KEY_VIOLATION, engine.errors.kindOf(failure))
    }

    @Test
    fun `count counts the rows`() {
        assertEquals(0L, write { repository.count() })
        add("A")
        add("B")
        assertEquals(2L, write { repository.count() })
    }

    @Test
    fun `markSystem flags the given rows returns the number changed and is idempotent`() {
        val a = add("A")
        val b = add("B")
        val c = add("C", isSystem = true)
        val d = add("D")

        assertEquals(2, write { repository.markSystem(listOf(a.id, b.id, c.id)) })
        assertEquals(0, write { repository.markSystem(listOf(a.id, b.id, c.id)) })
        assertTrue(assertNotNull(write { repository.getById(a.id) }).isSystem)
        assertTrue(assertNotNull(write { repository.getById(b.id) }).isSystem)
        assertFalse(assertNotNull(write { repository.getById(d.id) }).isSystem)
    }

    @Test
    fun `markSystem with no ids changes nothing`() {
        add("A")
        assertEquals(0, write { repository.markSystem(emptyList()) })
    }
}
