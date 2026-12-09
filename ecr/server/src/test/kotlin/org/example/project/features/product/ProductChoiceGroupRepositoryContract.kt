package org.example.project.features.product

import app.cash.sqldelight.db.QueryResult
import kotlinx.coroutines.runBlocking
import kotlinx.datetime.LocalDateTime
import org.example.project.db.DatabaseEngine
import org.example.project.db.DbErrorKind
import org.example.project.db.EcrTestSeeds
import org.example.project.features.product.data.repository.ChoiceGroupRepositoryImpl
import org.example.project.features.product.data.repository.ProductChoiceGroupRepositoryImpl
import org.example.project.features.product.domain.models.ChoiceGroupChange
import org.example.project.features.product.domain.repository.ProductChoiceGroupRepository
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** Behaviour [ProductChoiceGroupRepositoryImpl] must show on every engine; each call runs in the engine's write transaction. */
abstract class ProductChoiceGroupRepositoryContract {
    abstract fun newEngine(): DatabaseEngine

    /** Cleanup that must run once the engine is closed (deleting a database file). */
    protected open fun afterEngineClosed() = Unit

    protected lateinit var engine: DatabaseEngine
    private lateinit var repository: ProductChoiceGroupRepository

    /** The repository's clock; tests move it to tell writes apart. */
    private var clock = LocalDateTime(2030, 1, 1, 10, 0, 0, 0)

    @BeforeEach
    fun setUpContract() {
        engine = newEngine()
        clock = LocalDateTime(2030, 1, 1, 10, 0, 0, 0)
        repository = ProductChoiceGroupRepositoryImpl(engine) { clock }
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

    private fun product(): Long =
        write {
            val categoryId = EcrTestSeeds.productCategory(engine.driver)
            EcrTestSeeds.product(engine.driver, categoryId)
        }

    private fun group(name: String): Int = write { ChoiceGroupRepositoryImpl(engine) { clock }.create(ChoiceGroupChange(name, null, null, 0, 1, true)).id }

    /** A link written raw, so a test can fix the position (and the heap order) exactly. */
    private fun seed(
        productId: Long,
        groupId: Int,
        position: Int,
    ) = write {
        engine.driver.execute(
            null,
            "INSERT INTO product_choice_group(product_id, group_id, sort_position, updated_at) VALUES (?, ?, ?, '2030-01-01T00:00:00.000000')",
            3,
        ) {
            bindLong(0, productId)
            bindLong(1, groupId.toLong())
            bindLong(2, position.toLong())
        }
    }

    private fun count(sql: String): Long =
        write {
            engine.driver
                .executeQuery(null, sql, { cursor ->
                    cursor.next()
                    QueryResult.Value(requireNotNull(cursor.getLong(0)))
                }, 0)
                .value
        }

    @Test
    fun `replaceForProduct writes positions 0 to n-1 in the given order and replaces the set`() {
        val product = product()
        val g1 = group("G1")
        val g2 = group("G2")
        val g3 = group("G3")
        at(11)
        write { repository.replaceForProduct(product, listOf(g3, g1, g2)) }

        val links = write { repository.listForProduct(product) }
        assertEquals(listOf(g3, g1, g2), links.map { it.groupId })
        assertEquals(listOf(0, 1, 2), links.map { it.sortPosition })
        assertEquals(setOf(clock), links.map { it.updatedAt }.toSet())

        write { repository.replaceForProduct(product, listOf(g2)) }
        assertEquals(listOf(g2), write { repository.getGroupIdsForProduct(product) })
        assertEquals(1L, count("SELECT COUNT(*) FROM product_choice_group"))
        write { repository.replaceForProduct(product, emptyList()) }
        assertEquals(emptyList(), write { repository.getGroupIdsForProduct(product) })
    }

    /** Rows are seeded against the expected order (positions descending, then higher group id first), so only an ORDER BY yields it. */
    @Test
    fun `getGroupIdsForProduct orders by sort_position then group id`() {
        val product = product()
        val g1 = group("G1")
        val g2 = group("G2")
        val g3 = group("G3")
        val g4 = group("G4")
        seed(product, g4, 2)
        seed(product, g3, 1)
        seed(product, g2, 1)
        seed(product, g1, 0)

        assertEquals(listOf(g1, g2, g3, g4), write { repository.getGroupIdsForProduct(product) })
        assertEquals(listOf(g1, g2, g3, g4), write { repository.listForProduct(product) }.map { it.groupId })
    }

    @Test
    fun `list orders by product, sort_position and group`() {
        val p1 = product()
        val p2 = product()
        val g1 = group("G1")
        val g2 = group("G2")
        seed(p2, g2, 0)
        seed(p2, g1, 0)
        seed(p1, g2, 1)
        seed(p1, g1, 0)

        assertEquals(
            listOf(p1 to g1, p1 to g2, p2 to g1, p2 to g2),
            write { repository.list() }.map { it.productId to it.groupId },
        )
    }

    @Test
    fun `attachIfAbsent is true then false and appends at max plus one, 0 for a product without links`() {
        val product = product()
        val other = product()
        val g1 = group("G1")
        val g2 = group("G2")
        val g3 = group("G3")

        assertTrue(write { repository.attachIfAbsent(product, g1) })
        assertFalse(write { repository.attachIfAbsent(product, g1) })
        assertEquals(listOf(0), write { repository.listForProduct(product) }.map { it.sortPosition })

        seed(product, g3, 5)
        assertTrue(write { repository.attachIfAbsent(product, g2) })
        assertEquals(listOf(g1 to 0, g3 to 5, g2 to 6), write { repository.listForProduct(product) }.map { it.groupId to it.sortPosition })

        assertTrue(write { repository.attachIfAbsent(other, g2) })
        assertEquals(listOf(0), write { repository.listForProduct(other) }.map { it.sortPosition })
    }

    @Test
    fun `deleteForProducts removes only that group for those products and returns the count`() {
        val p1 = product()
        val p2 = product()
        val p3 = product()
        val g1 = group("G1")
        val g2 = group("G2")
        listOf(p1, p2, p3).forEach { p ->
            seed(p, g1, 0)
            seed(p, g2, 1)
        }

        assertEquals(2, write { repository.deleteForProducts(listOf(p1, p2), g1) })

        assertEquals(listOf(g2), write { repository.getGroupIdsForProduct(p1) })
        assertEquals(listOf(g2), write { repository.getGroupIdsForProduct(p2) })
        assertEquals(listOf(g1, g2), write { repository.getGroupIdsForProduct(p3) })
        assertEquals(0, write { repository.deleteForProducts(listOf(p1, p2), g1) })
        assertEquals(0, write { repository.deleteForProducts(emptySet(), g1) })
        assertEquals(4L, count("SELECT COUNT(*) FROM product_choice_group"))
    }

    /**
     * Written with the clock running backwards: A (12:00) is last, B1 and B2 tie at 11:00 and B2 is
     * written first, so only `ORDER BY updated_at, product_id, group_id` yields B1, B2, A.
     */
    @Test
    fun `updatedAfter is strict and orders by updated_at, product and group`() {
        val p1 = product()
        val p2 = product()
        val g1 = group("G1")
        val g2 = group("G2")
        val g3 = group("G3")
        at(12)
        write { repository.attachIfAbsent(p1, g2) }
        at(11)
        write { repository.attachIfAbsent(p2, g1) }
        write { repository.attachIfAbsent(p1, g1) }
        at(10)
        write { repository.attachIfAbsent(p1, g3) }
        at(9)
        write { repository.attachIfAbsent(p2, g3) }

        val since = LocalDateTime(2030, 1, 1, 10, 0, 0, 0)
        assertEquals(
            listOf(p1 to g1, p2 to g1, p1 to g2),
            write { repository.updatedAfter(since) }.map { it.productId to it.groupId },
        )
    }

    @Test
    fun `an unknown group is a foreign-key violation`() {
        val product = product()
        val failure = assertFailsWith<Throwable> { write { repository.attachIfAbsent(product, 99_999) } }
        assertEquals(DbErrorKind.FOREIGN_KEY_VIOLATION, engine.errors.kindOf(failure))
        val failureReplace = assertFailsWith<Throwable> { write { repository.replaceForProduct(product, listOf(99_999)) } }
        assertEquals(DbErrorKind.FOREIGN_KEY_VIOLATION, engine.errors.kindOf(failureReplace))
    }
}
