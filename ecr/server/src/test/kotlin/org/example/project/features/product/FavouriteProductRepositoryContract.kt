package org.example.project.features.product

import kotlinx.coroutines.runBlocking
import org.example.project.db.DatabaseEngine
import org.example.project.db.EcrTestSeeds
import org.example.project.features.product.data.repository.FavouriteProductRepositoryImpl
import org.example.project.features.product.domain.repository.FavouriteProductRepository
import org.example.project.money.Decimal
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import java.util.UUID
import kotlin.test.assertEquals
import kotlin.test.assertNull

/** Behaviour [FavouriteProductRepositoryImpl] must show on every engine; each call runs in the engine's write transaction. */
abstract class FavouriteProductRepositoryContract {
    abstract fun newEngine(): DatabaseEngine

    /** Cleanup that must run once the engine is closed (deleting a database file). */
    protected open fun afterEngineClosed() = Unit

    protected lateinit var engine: DatabaseEngine
    private lateinit var repository: FavouriteProductRepository

    @BeforeEach
    fun setUpContract() {
        engine = newEngine()
        repository = FavouriteProductRepositoryImpl(engine)
    }

    @AfterEach
    fun closeEngine() {
        engine.close()
        afterEngineClosed()
    }

    private fun <T> write(block: () -> T): T = runBlocking { engine.transactor.run(write = true, block = block) }

    /** [count] products in one category; returns their ids in creation order. */
    private fun products(count: Int): List<Long> =
        write {
            val category = EcrTestSeeds.productCategory(engine.driver)
            List(count) { EcrTestSeeds.product(engine.driver, category) }
        }

    /** Order lines in one fresh session: [lines] open ones, [cancelled] ones with status CANCELLED, as (productId, count). */
    private fun order(
        vararg lines: Pair<Long, Int>,
        cancelled: List<Pair<Long, Int>> = emptyList(),
    ) {
        write {
            val driver = engine.driver
            val vatId = EcrTestSeeds.vat(driver, "V${UUID.randomUUID().toString().take(6)}")
            val employee = EcrTestSeeds.employee(driver, UUID.randomUUID())
            val table = EcrTestSeeds.rTable(driver, EcrTestSeeds.locationType(driver))
            val session = EcrTestSeeds.tableSession(driver, table, employee)
            lines.forEach { (product, n) -> repeat(n) { EcrTestSeeds.orderItem(driver, session, product, vatId) } }
            cancelled.forEach { (product, n) ->
                repeat(n) {
                    val id = EcrTestSeeds.orderItem(driver, session, product, vatId)
                    driver.execute(null, "UPDATE t_order_item SET item_status = 'CANCELLED' WHERE id = $id", 0)
                }
            }
        }
    }

    @Test
    fun `ranking counts non-cancelled lines, highest first, ties by product id`() {
        val (p1, p2, p3, p4) = products(4)
        // Product 2's lines go in before product 1's, so insertion order alone would rank 2 first.
        order(p2 to 2, p1 to 2, p3 to 3, cancelled = listOf(p4 to 5, p1 to 4))

        assertEquals(listOf(p3, p1, p2), write { repository.topOrderedProductIds(10) })
        assertEquals(listOf(p3, p1), write { repository.topOrderedProductIds(2) })
    }

    @Test
    fun `replaceSlots writes slots 1 to n`() {
        val (p1, p2) = products(2)
        write { repository.replaceSlots(listOf(p2, p1), 20) }

        val slots = write { repository.list() }
        assertEquals(listOf(1L, 2L), slots.map { it.id })
        assertEquals(listOf(p2, p1), slots.map { it.productId })
        assertEquals(listOf(0, 1), slots.map { it.sortingPosition })
        slots.forEach {
            assertEquals(0L, it.orderCount)
            assertEquals(Decimal.parse("0.0000"), it.totalRevenue)
            assertEquals(0L, it.lastPeriodCount)
            assertEquals(Decimal.parse("0"), it.lastPeriodRevenue)
            assertEquals(30, it.periodDays)
            assertNull(it.calculatedAt)
        }
    }

    @Test
    fun `a shorter ranking clears the stale slots up to the limit`() {
        val (p1, p2, p3) = products(3)
        write { repository.replaceSlots(listOf(p1, p2, p3), 20) }
        write { repository.replaceSlots(listOf(p3, p1), 20) }

        val slots = write { repository.list() }
        assertEquals(listOf(1L, 2L), slots.map { it.id })
        assertEquals(listOf(p3, p1), slots.map { it.productId })
    }

    @Test
    fun `replaceSlots leaves slots above the limit untouched`() {
        val (p1, p2) = products(2)
        write {
            engine.driver.execute(null, "INSERT INTO favourite_product(id, product_id, sorting_position) VALUES (25, $p2, 24)", 0)
            repository.replaceSlots(listOf(p1), 20)
        }

        val slots = write { repository.list() }
        assertEquals(listOf(1L, 25L), slots.map { it.id })
        assertEquals(listOf(p1, p2), slots.map { it.productId })
    }

    @Test
    fun `list orders by sorting_position then id`() {
        val (p1, p2, p3) = products(3)
        write {
            val d = engine.driver
            d.execute(null, "INSERT INTO favourite_product(id, product_id, sorting_position) VALUES (3, $p1, 0)", 0)
            d.execute(null, "INSERT INTO favourite_product(id, product_id, sorting_position) VALUES (1, $p2, 1)", 0)
            d.execute(null, "INSERT INTO favourite_product(id, product_id, sorting_position) VALUES (2, $p3, 0)", 0)
        }

        assertEquals(listOf(2L, 3L, 1L), write { repository.list() }.map { it.id })
    }
}
