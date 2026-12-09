package org.example.project.ecr.db

import kotlinx.coroutines.runBlocking
import kotlinx.datetime.LocalDateTime
import org.example.project.catalog.ProductCategoryChange
import org.example.project.catalog.ProductCategoryDraft
import org.example.project.catalog.ProductCategoryRecord
import org.example.project.catalog.ProductCategoryRepository
import org.example.project.db.DatabaseEngine
import org.example.project.money.Decimal
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * Behaviour [ProductCategoryRepositoryImpl] must show on every engine. Subclasses supply a fresh,
 * empty database with the ecr schema per test through [newEngine]. Every repository call runs
 * inside `engine.transactor.run`, as a service would call it.
 */
abstract class ProductCategoryRepositoryContract {
    abstract fun newEngine(): DatabaseEngine

    abstract fun seedActiveProducts(
        categoryId: Int,
        count: Int,
    )

    abstract fun seedInactiveProducts(
        categoryId: Int,
        count: Int,
    )

    protected lateinit var engine: DatabaseEngine
    private lateinit var repository: ProductCategoryRepository

    @BeforeEach
    fun setUpContract() {
        engine = newEngine()
        repository = ProductCategoryRepositoryImpl(engine)
    }

    /**
     * Inserts [count] products into [categoryId], filling every NOT NULL column without a default; the
     * same SQL on both engines. Product numbers are unique across calls.
     */
    protected fun insertProducts(
        categoryId: Int,
        count: Int,
        active: Boolean,
    ) = write {
        repeat(count) {
            engine.driver.execute(
                null,
                "INSERT INTO product(product_number, \"name\", price, category_id, product_type, updated_at, is_active) " +
                    "VALUES (?, ?, ?, ?, ?, ?, ?)",
                7,
            ) {
                val number = "P-${productSeq++}"
                bindString(0, number)
                bindString(1, number)
                bindString(2, "1.0000")
                bindLong(3, categoryId.toLong())
                bindString(4, "FOOD")
                bindString(5, "2030-01-01T00:00:00.000000")
                bindBoolean(6, active)
            }
        }
    }

    private var productSeq = 1

    /** Cleanup that must run once the engine is closed (deleting a database file). */
    protected open fun afterEngineClosed() = Unit

    @AfterEach
    fun closeEngine() {
        engine.close()
        afterEngineClosed()
    }

    private fun <T> write(block: () -> T): T = runBlocking { engine.transactor.run(write = true, block = block) }

    private fun <T> read(block: () -> T): T = runBlocking { engine.transactor.run(write = false, block = block) }

    private fun draft(
        name: String,
        sortPosition: String? = null,
        isActive: Boolean = true,
        visibility: String = "EVERYWHERE",
        id: Int? = null,
    ) = ProductCategoryDraft(
        id = id,
        name = name,
        enName = null,
        chName = null,
        description = null,
        isActive = isActive,
        sortPosition = sortPosition?.let(Decimal::parse),
        visibility = visibility,
    )

    private fun change(
        name: String,
        sortPosition: String? = null,
    ) = ProductCategoryChange(
        name = name,
        enName = null,
        chName = null,
        description = null,
        isActive = true,
        sortPosition = sortPosition?.let(Decimal::parse),
        visibility = null,
    )

    private fun create(
        name: String,
        sortPosition: String? = null,
        isActive: Boolean = true,
        visibility: String = "EVERYWHERE",
    ): ProductCategoryRecord = write { repository.create(draft(name, sortPosition, isActive, visibility)) }

    @Test
    fun `create assigns next sort position after the last non-system category`() {
        val first = create("Contract A")
        val second = create("Contract B")
        val third = create("Contract C")
        assertEquals(Decimal.parse("1"), first.sortPosition)
        assertEquals(first.sortPosition + Decimal.ONE, second.sortPosition)
        assertEquals(second.sortPosition + Decimal.ONE, third.sortPosition)
    }

    @Test
    fun `create rejects a duplicate name`() {
        create("Contract Dup")
        val e = assertFailsWith<IllegalStateException> { create("Contract Dup") }
        assertEquals("Duplicate category name: Contract Dup", e.message)
    }

    @Test
    fun `create rejects blank name`() {
        val e = assertFailsWith<IllegalArgumentException> { create("   ") }
        assertEquals("name is required", e.message)
    }

    @Test
    fun `sort position outside plus minus 999 99999 is rejected`() {
        val message = "sortOrder must be between -999.99999 and 999.99999"
        assertEquals(message, assertFailsWith<IllegalArgumentException> { create("Too High", "1000") }.message)
        assertEquals(message, assertFailsWith<IllegalArgumentException> { create("Too Low", "-1000") }.message)
        val ok = create("Edge", "999.99999")
        assertEquals(Decimal.parse("999.99999"), ok.sortPosition)
        assertFailsWith<IllegalArgumentException> { write { repository.updateSortPosition(ok.id, Decimal.parse("1000")) } }
        assertFailsWith<IllegalArgumentException> { write { repository.update(ok.id, change("Edge", "-1000")) } }
    }

    @Test
    fun `sort position that rounds to plus minus 1000 at scale 5 is rejected`() {
        val message = "sortOrder must be between -999.99999 and 999.99999"
        assertEquals(message, assertFailsWith<IllegalArgumentException> { create("Rounds High", "999.999995") }.message)
        assertEquals(message, assertFailsWith<IllegalArgumentException> { create("Rounds Low", "-999.999995") }.message)
        val ok = create("Rounds Edge", "999.99999")
        assertEquals(Decimal.parse("999.99999"), ok.sortPosition)
        assertFailsWith<IllegalArgumentException> { write { repository.updateSortPosition(ok.id, Decimal.parse("999.999995")) } }
        assertFailsWith<IllegalArgumentException> { write { repository.update(ok.id, change("Rounds Edge", "-999.999995")) } }
        // Just below the rounding boundary stays accepted and is stored rounded.
        val below = assertNotNull(write { repository.updateSortPosition(ok.id, Decimal.parse("999.999994")) })
        assertEquals(Decimal.parse("999.99999"), below.sortPosition)
    }

    @Test
    fun `sort position reads back at scale 5`() {
        val created = create("Scaled", "2.5")
        assertEquals(5, created.sortPosition.scale)
        assertEquals(Decimal.parse("2.5"), created.sortPosition)
        val loaded = assertNotNull(read { repository.byId(created.id) })
        assertEquals(5, loaded.sortPosition.scale)
    }

    @Test
    fun `all orders numerically including negatives`() {
        create("Pos Ten", "10")
        create("Neg Five", "-5")
        create("Pos Two", "2")
        create("Neg Half", "-0.5")
        val ours = read { repository.all(includeInactive = true) }.filter { it.name.startsWith("Pos ") || it.name.startsWith("Neg ") }
        assertEquals(listOf("Neg Five", "Neg Half", "Pos Two", "Pos Ten"), ours.map { it.name })
    }

    @Test
    fun `ordering is exact for close and negative positions`() {
        create("Close High", "999.99999")
        create("Close Low", "999.99998")
        create("Minus Five", "-5")
        create("Minus Half", "-0.5")
        create("Zero", "0")
        val positions = read { repository.all(includeInactive = true) }.map { it.sortPosition }
        assertEquals(listOf("-5", "-0.5", "0", "999.99998", "999.99999").map(Decimal::parse), positions)
    }

    @Test
    fun `byVisibility returns active categories in the given scopes only`() {
        create("Vis Till", visibility = "TILL")
        create("Vis Web", visibility = "WEB")
        create("Vis Inactive Till", isActive = false, visibility = "TILL")
        val till = read { repository.byVisibility(listOf("TILL")) }.map { it.name }
        assertTrue("Vis Till" in till)
        assertTrue("Vis Web" !in till)
        assertTrue("Vis Inactive Till" !in till)
        val both = read { repository.byVisibility(listOf("TILL", "WEB")) }.map { it.name }
        assertTrue("Vis Till" in both && "Vis Web" in both)
        assertTrue(read { repository.byVisibility(emptyList()) }.isEmpty())
    }

    @Test
    fun `update refuses a name owned by another category`() {
        create("Owner One")
        val other = create("Owner Two")
        val e = assertFailsWith<IllegalStateException> { write { repository.update(other.id, change("Owner One")) } }
        assertEquals("Duplicate category name: Owner One", e.message)
        // Keeping its own name is fine.
        val kept = assertNotNull(write { repository.update(other.id, change("Owner Two", "7")) })
        assertEquals(Decimal.parse("7"), kept.sortPosition)
    }

    @Test
    fun `updatedAfter is strictly greater than`() {
        val a = create("Sync A")
        Thread.sleep(5)
        val b = create("Sync B")
        assertTrue(b.updatedAt > a.updatedAt)
        val afterA = read { repository.updatedAfter(a.updatedAt) }.map { it.name }
        assertTrue("Sync B" in afterA)
        assertTrue("Sync A" !in afterA)
        assertTrue(read { repository.updatedAfter(b.updatedAt) }.none { it.name == "Sync B" })
    }

    @Test
    fun `updatedAt round trips to the microsecond`() {
        val created = create("Micro")
        val loaded = assertNotNull(read { repository.byId(created.id) })
        assertEquals(created.updatedAt, loaded.updatedAt)
        assertEquals(created.updatedAt, truncatedToMicros(loaded.updatedAt))
    }

    private fun truncatedToMicros(value: LocalDateTime): LocalDateTime =
        LocalDateTime(
            value.year,
            value.month,
            value.day,
            value.hour,
            value.minute,
            value.second,
            value.nanosecond / 1000 * 1000,
        )

    @Test
    fun `updated_at comes from the injected clock, truncated to the microsecond`() {
        val fixed = LocalDateTime(2030, 1, 2, 3, 4, 5, 123_456_789)
        val clocked = ProductCategoryRepositoryImpl(engine, now = { fixed })
        val created = write { clocked.create(draft("Clocked")) }
        val expected = LocalDateTime(2030, 1, 2, 3, 4, 5, 123_456_000)
        assertEquals(expected, created.updatedAt)
        assertEquals(expected, read { clocked.byId(created.id) }?.updatedAt)
    }

    @Test
    fun `countActiveProducts ignores inactive products`() {
        val category = create("Counted")
        seedActiveProducts(category.id, 3)
        seedInactiveProducts(category.id, 2)
        assertEquals(3L, read { repository.countActiveProducts(category.id) })
        val empty = create("Counted Empty")
        assertEquals(0L, read { repository.countActiveProducts(empty.id) })
    }

    @Test
    fun `count counts active and inactive categories, and deleteAll removes every one`() {
        val before = read { repository.count() }
        create("Count A")
        create("Count B", isActive = false)
        assertEquals(before + 2, read { repository.count() })

        write { repository.deleteAll() }

        assertEquals(0L, read { repository.count() })
        assertEquals(emptyList(), read { repository.all(includeInactive = true) })
    }

    @Test
    fun `deleteAll refuses while a product still references a category`() {
        val category = create("Still Referenced")
        seedActiveProducts(category.id, 1)

        assertFailsWith<Exception> { write { repository.deleteAll() } }
        assertNotNull(read { repository.byId(category.id) })
    }

    @Test
    fun `explicit id create then auto id create does not collide`() {
        val explicit = write { repository.create(draft("Explicit", id = 50)) }
        assertEquals(50, explicit.id)
        val generated = create("Generated")
        assertTrue(generated.id > 50, "generated id ${generated.id} must follow the explicit one")
    }

    @Test
    fun `a category created without visibility gets EVERYWHERE`() {
        // ProductCategoryDraft requires a visibility, so the schema default is exercised by a raw insert.
        write {
            engine.driver.execute(
                null,
                "INSERT INTO product_category(name, sort_position, updated_at) VALUES ('Raw', '1.00000', '2030-01-01T00:00:00.000000')",
                0,
            )
        }
        val raw = assertNotNull(read { repository.byName("Raw") })
        assertEquals("EVERYWHERE", raw.visibility)
        assertEquals(true, raw.isActive)
    }

    @Test
    fun `concurrent creates of one name yield exactly one winner`() {
        val threads = 8
        val pool = Executors.newFixedThreadPool(threads)
        val start = CountDownLatch(1)
        try {
            val futures =
                (1..threads).map {
                    pool.submit<Result<ProductCategoryRecord>> {
                        start.await()
                        runCatching { write { repository.create(draft("Race")) } }
                    }
                }
            start.countDown()
            val results = futures.map { it.get(60, TimeUnit.SECONDS) }
            assertEquals(1, results.count { it.isSuccess }, "exactly one create must win")
            val failures = results.mapNotNull { it.exceptionOrNull() }
            assertEquals(threads - 1, failures.size)
            failures.forEach { failure ->
                assertTrue(failure is IllegalStateException, "unexpected failure: $failure")
                assertTrue(failure.message.orEmpty().startsWith("Duplicate category name"), "unexpected message: ${failure.message}")
            }
            assertEquals(1, read { repository.all(includeInactive = true) }.count { it.name == "Race" })
        } finally {
            pool.shutdownNow()
        }
    }
}
