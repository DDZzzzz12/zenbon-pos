package org.example.project.features.table

import kotlinx.coroutines.runBlocking
import kotlinx.datetime.LocalDateTime
import org.example.project.core.domain.enums.room.RoomElementType
import org.example.project.db.DatabaseEngine
import org.example.project.db.DbErrorKind
import org.example.project.db.EcrTestSeeds
import org.example.project.features.table.data.repository.RoomElementRepositoryImpl
import org.example.project.features.table.domain.models.RoomElementFilter
import org.example.project.features.table.domain.models.RoomElementRecord
import org.example.project.features.table.domain.models.RoomElementValues
import org.example.project.features.table.domain.repository.RoomElementRepository
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Behaviour [RoomElementRepositoryImpl] must show on every engine; each call runs in the engine's write transaction. */
abstract class RoomElementRepositoryContract {
    abstract fun newEngine(): DatabaseEngine

    /** Cleanup that must run once the engine is closed (deleting a database file). */
    protected open fun afterEngineClosed() = Unit

    protected lateinit var engine: DatabaseEngine
    private lateinit var repository: RoomElementRepository
    private var clock = LocalDateTime(2031, 5, 6, 7, 8, 9)
    private var locationA = 0L
    private var locationB = 0L

    @BeforeEach
    fun setUpContract() {
        engine = newEngine()
        repository = RoomElementRepositoryImpl(engine) { clock }
        locationA = write { EcrTestSeeds.locationType(engine.driver) }
        locationB = write { EcrTestSeeds.locationType(engine.driver) }
    }

    @AfterEach
    fun closeEngine() {
        engine.close()
        afterEngineClosed()
    }

    private fun <T> write(block: () -> T): T = runBlocking { engine.transactor.run(write = true, block = block) }

    private fun values(
        type: RoomElementType = RoomElementType.WALL,
        location: Long = locationA,
        x: Float = 1f,
        rotation: Float = 0f,
        metadata: String? = null,
    ) = RoomElementValues(type, x, 2f, 3f, 4f, rotation, location, metadata)

    private fun add(v: RoomElementValues = values()): RoomElementRecord = write { repository.create(v) }

    private fun ids(records: List<RoomElementRecord>) = records.map { it.id }

    @Test
    fun `create then findById returns every field`() {
        val v = RoomElementValues(RoomElementType.DOOR, 0.1f, 1234.5677f, 7.25f, 0.5f, 0.0f, locationB, "{\"k\":1}")

        val created = add(v)
        val read = assertNotNull(write { repository.findById(created.id) })

        assertEquals(created, read)
        assertEquals(RoomElementType.DOOR, read.elementType)
        assertEquals(0.1f, read.positionX)
        assertEquals(1234.5677f, read.positionY)
        assertEquals(7.25f, read.width)
        assertEquals(0.5f, read.height)
        assertEquals(0.0f, read.rotation)
        assertEquals(locationB, read.locationTypeId)
        assertEquals("{\"k\":1}", read.metadata)
        assertEquals(clock, read.createdAt)
        assertEquals(clock, read.updatedAt)
        assertNull(write { repository.findById(created.id + 1000) })
    }

    @Test
    fun `list filters by type and location type and orders by element_id`() {
        val a = add(values(RoomElementType.WALL, locationA))
        val b = add(values(RoomElementType.DOOR, locationA))
        val c = add(values(RoomElementType.WALL, locationB))
        val d = add(values(RoomElementType.WALL, locationA))
        // Touch the first row: on Postgres an updated row moves behind the others in a heap scan.
        write { repository.update(a.id, values(RoomElementType.WALL, locationA, x = 9f)) }

        assertEquals(listOf(a.id, b.id, c.id, d.id), ids(write { repository.list(RoomElementFilter(null, null), null, null) }))
        assertEquals(listOf(a.id, c.id, d.id), ids(write { repository.list(RoomElementFilter(RoomElementType.WALL, null), null, null) }))
        assertEquals(listOf(a.id, b.id, d.id), ids(write { repository.list(RoomElementFilter(null, locationA), null, null) }))
        assertEquals(listOf(a.id, d.id), ids(write { repository.list(RoomElementFilter(RoomElementType.WALL, locationA), null, null) }))
        assertTrue(write { repository.list(RoomElementFilter(RoomElementType.DOOR, locationB), null, null) }.isEmpty())
    }

    @Test
    fun `list applies limit only when offset is null or positive`() {
        val first = add()
        val second = add()
        val third = add()
        write { repository.update(first.id, values(x = 5f)) }
        val all = RoomElementFilter(null, null)

        assertEquals(listOf(first.id, second.id, third.id), ids(write { repository.list(all, 1, 0) }))
        assertEquals(listOf(second.id), ids(write { repository.list(all, 1, 1) }))
        assertEquals(listOf(first.id), ids(write { repository.list(all, 1, null) }))
        assertEquals(listOf(second.id, third.id), ids(write { repository.list(all, null, 1) }))
    }

    @Test
    fun `list ignores a negative offset or limit`() {
        val first = add()
        val second = add()
        val third = add()
        write { repository.update(first.id, values(x = 5f)) }
        val all = RoomElementFilter(null, null)
        val everything = listOf(first.id, second.id, third.id)

        // A negative offset is not a page: the whole list, limit included, as offset = 0.
        assertEquals(everything, ids(write { repository.list(all, 1, -1) }))
        assertEquals(everything, ids(write { repository.list(all, null, -5) }))
        // A negative limit is no limit.
        assertEquals(everything, ids(write { repository.list(all, -1, null) }))
        assertEquals(listOf(second.id, third.id), ids(write { repository.list(all, -1, 1) }))
    }

    @Test
    fun `update writes the values whole and stamps updated_at`() {
        val created = add(values(metadata = "m"))
        clock = LocalDateTime(2031, 5, 6, 8, 0, 0)

        val updated =
            assertNotNull(write { repository.update(created.id, values(RoomElementType.WINDOW, locationB, x = 42.5f, rotation = 90f, metadata = null)) })

        assertEquals(RoomElementType.WINDOW, updated.elementType)
        assertEquals(42.5f, updated.positionX)
        assertEquals(90f, updated.rotation)
        assertEquals(locationB, updated.locationTypeId)
        assertNull(updated.metadata)
        assertEquals(created.createdAt, updated.createdAt)
        assertEquals(clock, updated.updatedAt)
        assertEquals(updated, write { repository.findById(created.id) })
        assertNull(write { repository.update(created.id + 1000, values()) })
    }

    @Test
    fun `delete reports whether a row was removed`() {
        val created = add()

        assertTrue(write { repository.delete(created.id) })
        assertFalse(write { repository.delete(created.id) })
        assertNull(write { repository.findById(created.id) })
    }

    @Test
    fun `updatedAfter is strict and ordered by id`() {
        val start = clock
        val first = add()
        clock = LocalDateTime(2031, 5, 6, 7, 8, 10)
        val second = add()
        clock = LocalDateTime(2031, 5, 6, 7, 8, 11)
        // first is now the most recently updated row, yet still sorts first by id.
        write { repository.update(first.id, values(x = 3f)) }

        assertEquals(listOf(first.id, second.id), ids(write { repository.updatedAfter(start) }))
        // A row stamped exactly at `since` is excluded.
        assertEquals(listOf(first.id), ids(write { repository.updatedAfter(LocalDateTime(2031, 5, 6, 7, 8, 10)) }))
        assertTrue(write { repository.updatedAfter(LocalDateTime(2031, 5, 6, 7, 8, 11)) }.isEmpty())
    }

    @Test
    fun `an unknown location type is a foreign key violation`() {
        val failure = assertFailsWith<Throwable> { add(values(location = 99_999)) }

        assertEquals(DbErrorKind.FOREIGN_KEY_VIOLATION, engine.errors.kindOf(failure))
    }
}
