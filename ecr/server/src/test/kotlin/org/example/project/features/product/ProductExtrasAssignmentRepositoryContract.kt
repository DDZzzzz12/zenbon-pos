package org.example.project.features.product

import kotlinx.coroutines.runBlocking
import kotlinx.datetime.LocalDateTime
import org.example.project.db.DatabaseEngine
import org.example.project.db.DbErrorKind
import org.example.project.db.EcrTestSeeds
import org.example.project.features.product.data.repository.ProductExtrasAssignmentRepositoryImpl
import org.example.project.features.product.data.repository.ProductExtrasRepositoryImpl
import org.example.project.features.product.domain.models.ProductExtrasAssignment
import org.example.project.features.product.domain.models.ProductExtrasChange
import org.example.project.features.product.domain.repository.ProductExtrasAssignmentRepository
import org.example.project.money.Decimal
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** Behaviour [ProductExtrasAssignmentRepositoryImpl] must show on every engine; each call runs in the engine's write transaction. */
abstract class ProductExtrasAssignmentRepositoryContract {
    abstract fun newEngine(): DatabaseEngine

    /** Cleanup that must run once the engine is closed (deleting a database file). */
    protected open fun afterEngineClosed() = Unit

    protected lateinit var engine: DatabaseEngine
    private lateinit var repository: ProductExtrasAssignmentRepository

    /** The repository's clock; tests move it to tell writes apart. */
    private var clock = LocalDateTime(2030, 1, 1, 10, 0, 0, 0)

    @BeforeEach
    fun setUpContract() {
        engine = newEngine()
        clock = LocalDateTime(2030, 1, 1, 10, 0, 0, 0)
        repository = ProductExtrasAssignmentRepositoryImpl(engine) { clock }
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

    private fun extra(name: String): Int =
        write {
            ProductExtrasRepositoryImpl(engine) { clock }.create(ProductExtrasChange(name, null, null, Decimal.parse("1.00"), true)).id
        }

    /** A pair written raw, so a test can fix the heap order exactly. */
    private fun seed(
        productId: Long,
        extrasId: Int,
    ) = write {
        engine.driver.execute(
            null,
            "INSERT INTO product_extras_assignment(product_id, extras_id, updated_at) VALUES (?, ?, '2030-01-01T00:00:00.000000')",
            2,
        ) {
            bindLong(0, productId)
            bindLong(1, extrasId.toLong())
        }
    }

    private fun pair(
        productId: Long,
        extrasId: Int,
    ) = ProductExtrasAssignment(productId, extrasId)

    @Test
    fun `list hides an inactive product's pairs unless asked and orders by product then extra`() {
        val p1 = product()
        val p2 = product()
        val e1 = extra("E1")
        val e2 = extra("E2")
        seed(p2, e2)
        seed(p2, e1)
        seed(p1, e2)
        seed(p1, e1)

        val all = listOf(pair(p1, e1), pair(p1, e2), pair(p2, e1), pair(p2, e2))
        assertEquals(all, write { repository.list(null) })
        assertEquals(all, write { repository.list(true) })

        write { engine.driver.execute(null, "UPDATE product SET is_active = FALSE WHERE id = ?", 1) { bindLong(0, p2) } }
        val active = listOf(pair(p1, e1), pair(p1, e2))
        assertEquals(active, write { repository.list(null) })
        assertEquals(active, write { repository.list(false) })
        assertEquals(all, write { repository.list(true) })
    }

    @Test
    fun `createIfAbsent is true then false and stamps updated_at`() {
        val product = product()
        val extra = extra("E")
        at(12)

        assertTrue(write { repository.createIfAbsent(product, extra) })
        assertFalse(write { repository.createIfAbsent(product, extra) })

        assertEquals(listOf(pair(product, extra)), write { repository.listForProduct(product) })
        assertEquals(listOf(pair(product, extra)), write { repository.updatedAfter(LocalDateTime(2030, 1, 1, 11, 59, 0, 0)) })
        assertEquals(emptyList(), write { repository.updatedAfter(LocalDateTime(2030, 1, 1, 12, 0, 0, 0)) })
    }

    @Test
    fun `listForProduct orders by extra and ignores other products`() {
        val p1 = product()
        val p2 = product()
        val e1 = extra("E1")
        val e2 = extra("E2")
        seed(p1, e2)
        seed(p2, e1)
        seed(p1, e1)

        assertEquals(listOf(pair(p1, e1), pair(p1, e2)), write { repository.listForProduct(p1) })
        assertEquals(emptyList(), write { repository.listForProduct(99_999) })
    }

    @Test
    fun `delete is true for an existing pair and false otherwise`() {
        val product = product()
        val e1 = extra("E1")
        val e2 = extra("E2")
        seed(product, e1)
        seed(product, e2)

        assertTrue(write { repository.delete(product, e1) })
        assertFalse(write { repository.delete(product, e1) })
        assertEquals(listOf(pair(product, e2)), write { repository.listForProduct(product) })
    }

    @Test
    fun `deleteForProducts touches only that extra and returns the count, an empty set is 0`() {
        val p1 = product()
        val p2 = product()
        val p3 = product()
        val e1 = extra("E1")
        val e2 = extra("E2")
        listOf(p1, p2, p3).forEach { p ->
            seed(p, e1)
            seed(p, e2)
        }

        assertEquals(2, write { repository.deleteForProducts(listOf(p1, p2), e1) })

        assertEquals(listOf(pair(p1, e2), pair(p2, e2), pair(p3, e1), pair(p3, e2)), write { repository.list(true) })
        assertEquals(0, write { repository.deleteForProducts(listOf(p1, p2), e1) })
        assertEquals(0, write { repository.deleteForProducts(emptyList(), e1) })
    }

    /**
     * Written with the clock running backwards: A (12:00) is last, B1 and B2 tie at 11:00 and B2 is
     * written first, so only `ORDER BY updated_at, product_id, extras_id` yields B1, B2, A.
     */
    @Test
    fun `updatedAfter is strict and orders by updated_at, product and extra`() {
        val p1 = product()
        val p2 = product()
        val e1 = extra("E1")
        val e2 = extra("E2")
        val e3 = extra("E3")
        at(12)
        write { repository.createIfAbsent(p1, e1) }
        at(11)
        write { repository.createIfAbsent(p2, e2) }
        write { repository.createIfAbsent(p1, e2) }
        at(10)
        write { repository.createIfAbsent(p1, e3) }
        at(9)
        write { repository.createIfAbsent(p2, e3) }

        val since = LocalDateTime(2030, 1, 1, 10, 0, 0, 0)
        assertEquals(listOf(pair(p1, e2), pair(p2, e2), pair(p1, e1)), write { repository.updatedAfter(since) })
    }

    @Test
    fun `an unknown extra or product is a foreign-key violation`() {
        val product = product()
        val extra = extra("E")
        val unknownExtra = assertFailsWith<Throwable> { write { repository.createIfAbsent(product, 99_999) } }
        assertEquals(DbErrorKind.FOREIGN_KEY_VIOLATION, engine.errors.kindOf(unknownExtra))
        val unknownProduct = assertFailsWith<Throwable> { write { repository.createIfAbsent(99_999, extra) } }
        assertEquals(DbErrorKind.FOREIGN_KEY_VIOLATION, engine.errors.kindOf(unknownProduct))
    }
}
