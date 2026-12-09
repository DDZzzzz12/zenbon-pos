package org.example.project.features.product

import app.cash.sqldelight.db.QueryResult
import app.cash.sqldelight.db.SqlCursor
import app.cash.sqldelight.db.SqlDriver
import app.cash.sqldelight.db.SqlPreparedStatement
import kotlinx.coroutines.runBlocking
import kotlinx.datetime.LocalDateTime
import org.example.project.db.DatabaseEngine
import org.example.project.features.product.data.repository.ProductExtrasRepositoryImpl
import org.example.project.features.product.domain.models.ProductExtrasChange
import org.example.project.features.product.domain.models.ProductExtrasRecord
import org.example.project.features.product.domain.repository.ProductExtrasRepository
import org.example.project.money.Decimal
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Behaviour [ProductExtrasRepositoryImpl] must show on every engine; each call runs in the engine's write transaction. */
abstract class ProductExtrasRepositoryContract {
    abstract fun newEngine(): DatabaseEngine

    /** Cleanup that must run once the engine is closed (deleting a database file). */
    protected open fun afterEngineClosed() = Unit

    protected lateinit var engine: DatabaseEngine
    private lateinit var repository: ProductExtrasRepository

    /** The repository's clock; tests move it to tell writes apart. */
    private var clock = LocalDateTime(2030, 1, 1, 10, 0, 0, 0)

    @BeforeEach
    fun setUpContract() {
        engine = newEngine()
        clock = LocalDateTime(2030, 1, 1, 10, 0, 0, 0)
        repository = ProductExtrasRepositoryImpl(engine) { clock }
    }

    @AfterEach
    fun closeEngine() {
        engine.close()
        afterEngineClosed()
    }

    private fun <T> write(block: () -> T): T = runBlocking { engine.transactor.run(write = true, block = block) }

    private fun at(
        hour: Int,
        minute: Int = 0,
    ) {
        clock = LocalDateTime(2030, 1, 1, hour, minute, 0, 0)
    }

    private fun change(
        name: String = "X",
        price: String = "1.00",
        isActive: Boolean = true,
        enName: String? = null,
        chName: String? = null,
    ) = ProductExtrasChange(name, enName, chName, Decimal.parse(price), isActive)

    private fun add(
        name: String,
        price: String = "1.00",
    ): ProductExtrasRecord = write { repository.create(change(name, price)) }

    @Test
    fun `create then findById returns every field`() {
        at(11, 30)
        val created = write { repository.create(change("Cheese", "1.5", isActive = true, enName = "Cheese EN", chName = "芝士")) }
        val read = assertNotNull(write { repository.findById(created.id) })

        assertEquals(created, read)
        assertEquals("Cheese", read.name)
        assertEquals("Cheese EN", read.enName)
        assertEquals("芝士", read.chName)
        assertEquals("1.5000", read.price.toPlainString())
        assertTrue(read.price.compareTo(Decimal.parse("1.5")) == 0)
        assertTrue(read.isActive)
        assertEquals(clock, read.updatedAt)
        assertNull(read.linkedProductId)
    }

    @Test
    fun `price is rounded HALF_UP to scale 4`() {
        assertEquals("0.1235", add("T", "0.12345").price.toPlainString())
    }

    @Test
    fun `two extras may share a name and nameTaken sees both with and without an exclusion`() {
        val first = add("Same")
        val second = add("Same")

        assertTrue(write { repository.nameTaken("Same") })
        assertFalse(write { repository.nameTaken("Other") })
        // Excluding one of two namesakes still finds the other; excluding the only holder finds none.
        assertTrue(write { repository.nameTaken("Same", excludeId = first.id) })
        write { repository.deactivate(second.id) }
        assertTrue(write { repository.nameTaken("Same", excludeId = first.id) }) // an inactive namesake still counts
        val lone = add("Lone")
        assertFalse(write { repository.nameTaken("Lone", excludeId = lone.id) })
    }

    /**
     * Rows are updated out of id order so a heap scan (PostgreSQL) would return them reordered; SQLite
     * scans by rowid, where this cannot reorder, and passes on the id order alone.
     */
    @Test
    fun `list hides inactive unless asked and orders by id`() {
        val first = add("B")
        val second = add("A")
        val third = add("C")
        write { repository.update(first.id, change("B2")) }
        write { repository.deactivate(second.id) }

        assertEquals(listOf(first.id, third.id), write { repository.list(false) }.map { it.id })
        assertEquals(listOf(first.id, second.id, third.id), write { repository.list(true) }.map { it.id })
    }

    @Test
    fun `findByIds returns the known ids, ignores unknown ones and an empty set answers empty`() {
        val a = add("A")
        val b = add("B")
        add("C")

        val found = write { repository.findByIds(listOf(b.id, 9_999, a.id)) }
        assertEquals(setOf(a.id, b.id), found.keys)
        assertEquals("B", found.getValue(b.id).name)
        assertEquals(emptyMap(), write { repository.findByIds(emptySet()) })
    }

    @Test
    fun `findByIds chunks past 500 ids, keyed by id in id order`() {
        val extras = write { (1..1_001).map { repository.create(change("E$it")) } }
        // Rewrite the lowest row last, so a heap scan (PostgreSQL) returns it after the others.
        write { repository.update(extras.first().id, change("E1-touched")) }
        val ids = extras.map { it.id }

        val queries = AtomicInteger()
        val counting = ProductExtrasRepositoryImpl(countingQueries(queries)) { clock }

        val found = write { counting.findByIds(ids.reversed() + ids.take(3) + 9_999_999) }

        assertEquals(3, queries.get(), "1002 distinct ids in chunks of 500")
        assertEquals(ids, found.keys.toList(), "every known id once, in id order")
        assertTrue(found.all { (id, extra) -> extra.id == id })
        assertEquals("E1-touched", found.getValue(ids.first()).name)
        assertEquals(emptyMap(), write { counting.findByIds(emptyList()) })
        assertEquals(3, queries.get(), "an empty set runs no query")
    }

    /** [engine] with a driver that counts the queries it runs into [count]. */
    private fun countingQueries(count: AtomicInteger): DatabaseEngine {
        val real = engine.driver
        val driver =
            object : SqlDriver by real {
                override fun <R> executeQuery(
                    identifier: Int?,
                    sql: String,
                    mapper: (SqlCursor) -> QueryResult<R>,
                    parameters: Int,
                    binders: (SqlPreparedStatement.() -> Unit)?,
                ): QueryResult<R> {
                    count.incrementAndGet()
                    return real.executeQuery(identifier, sql, mapper, parameters, binders)
                }
            }
        return object : DatabaseEngine by engine {
            override val driver: SqlDriver = driver
        }
    }

    @Test
    fun `update writes every field and stamps updated_at, an unknown id is null`() {
        val created = add("Old", "1.00")
        at(12)
        val updated =
            assertNotNull(write { repository.update(created.id, change("New", "2.25", isActive = false, enName = "En", chName = "Ch")) })

        assertEquals("New", updated.name)
        assertEquals("En", updated.enName)
        assertEquals("Ch", updated.chName)
        assertEquals("2.2500", updated.price.toPlainString())
        assertFalse(updated.isActive)
        assertEquals(LocalDateTime(2030, 1, 1, 12, 0, 0, 0), updated.updatedAt)
        assertEquals(updated, write { repository.findById(created.id) })
        assertNull(write { repository.update(9_999, change()) })
    }

    @Test
    fun `deactivate keeps the row and stamps it, an unknown id is false`() {
        val created = add("T")
        at(13)
        assertTrue(write { repository.deactivate(created.id) })

        val read = assertNotNull(write { repository.findById(created.id) })
        assertFalse(read.isActive)
        assertEquals("T", read.name)
        assertEquals(LocalDateTime(2030, 1, 1, 13, 0, 0, 0), read.updatedAt)
        assertFalse(write { repository.deactivate(9_999) })
    }

    /**
     * Inserted out of timestamp order (the clock runs backwards), B and C tie on `updated_at` and B is
     * rewritten after C so its heap tuple moves behind C: only `ORDER BY updated_at, id` yields B, C, A, E.
     */
    @Test
    fun `updatedAfter is strict, includes deactivations and orders by updated_at then id`() {
        at(12)
        val a = add("A")
        at(11)
        val b = add("B")
        val c = add("C")
        at(10)
        add("D at since")
        at(9)
        add("E before since")
        at(11)
        write { repository.update(b.id, change("B2")) }
        at(13)
        val deactivated = add("F").also { write { repository.deactivate(it.id) } }

        val since = LocalDateTime(2030, 1, 1, 10, 0, 0, 0)
        assertEquals(listOf(b.id, c.id, a.id, deactivated.id), write { repository.updatedAfter(since) }.map { it.id })
    }

    @Test
    fun `deleteAll empties the table`() {
        add("A")
        add("B")
        write { repository.deleteAll() }
        assertEquals(emptyList(), write { repository.list(true) })
    }
}
