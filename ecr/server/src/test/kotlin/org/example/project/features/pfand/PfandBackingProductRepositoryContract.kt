package org.example.project.features.pfand

import kotlinx.coroutines.runBlocking
import kotlinx.datetime.LocalDateTime
import org.example.project.catalog.ProductCategoryDraft
import org.example.project.catalog.ProductCategoryRepository
import org.example.project.core.domain.enums.product.ProductType
import org.example.project.db.DatabaseEngine
import org.example.project.ecr.db.ProductCategoryRepositoryImpl
import org.example.project.features.pfand.data.repository.PfandBackingProductRepositoryImpl
import org.example.project.features.pfand.data.repository.PfandTypeRepositoryImpl
import org.example.project.features.pfand.domain.models.PfandTypeRecord
import org.example.project.features.pfand.domain.repository.PfandBackingProductRepository
import org.example.project.features.product.data.repository.ProductRepositoryImpl
import org.example.project.features.product.domain.models.ProductRecord
import org.example.project.money.Decimal
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Behaviour [PfandBackingProductRepositoryImpl] must show on every engine; each call runs in the engine's write transaction. */
abstract class PfandBackingProductRepositoryContract {
    abstract fun newEngine(): DatabaseEngine

    /** Cleanup that must run once the engine is closed (deleting a database file). */
    protected open fun afterEngineClosed() = Unit

    protected lateinit var engine: DatabaseEngine
    private lateinit var backing: PfandBackingProductRepository
    private lateinit var types: PfandTypeRepositoryImpl
    private lateinit var products: ProductRepositoryImpl
    private lateinit var categories: ProductCategoryRepository

    /** The repositories' clock; tests move it to tell writes apart. */
    private var clock = LocalDateTime(2030, 1, 1, 10, 0, 0, 0)

    @BeforeEach
    fun setUpContract() {
        engine = newEngine()
        clock = LocalDateTime(2030, 1, 1, 10, 0, 0, 0)
        categories = ProductCategoryRepositoryImpl(engine) { clock }
        backing = PfandBackingProductRepositoryImpl(engine, categories) { clock }
        types = PfandTypeRepositoryImpl(engine) { clock }
        products = ProductRepositoryImpl(engine) { clock }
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

    private fun type(
        name: String,
        value: String = "0.25",
    ): PfandTypeRecord = write { types.create(name, Decimal.parse(value), "A") }

    private fun deposit(id: Long): ProductRecord? = write { products.findByNumber("PFAND-$id") }

    private fun returned(id: Long): ProductRecord? = write { products.findByNumber("LEERGUT-$id") }

    @Test
    fun `seed creates both backing products with every field in the PFAND category`() {
        val type = type("Einweg", "0.25")
        write { backing.seed(type) }

        val deposit = assertNotNull(deposit(type.id))
        assertEquals("Einweg Pfand", deposit.name)
        assertEquals("Einweg Pfand", deposit.enName)
        assertEquals("Einweg Pfand", deposit.chName)
        assertEquals("0.2500", deposit.price.toPlainString())
        assertEquals(ProductType.OTHERS, deposit.productType)
        assertTrue(deposit.isDeposit)
        assertFalse(deposit.isDepositReturn)
        assertEquals(type.id, deposit.pfandTypeId)
        assertEquals("Einweg", deposit.pfandTypeName)
        assertTrue(deposit.isActive)
        assertNull(deposit.description)
        assertNull(deposit.code)
        assertNull(deposit.imageUrl)
        assertFalse(deposit.allowCustomPrice)
        assertEquals(clock, deposit.updatedAt)

        val refund = assertNotNull(returned(type.id))
        assertEquals("Einweg Rückgabe", refund.name)
        assertEquals("Einweg Rückgabe", refund.enName)
        assertEquals("Einweg Rückgabe", refund.chName)
        assertEquals("0.2500", refund.price.toPlainString())
        assertEquals(ProductType.OTHERS, refund.productType)
        assertFalse(refund.isDeposit)
        assertTrue(refund.isDepositReturn)
        assertEquals(type.id, refund.pfandTypeId)
        assertTrue(refund.isActive)
        assertEquals(clock, refund.updatedAt)

        assertEquals(deposit.categoryId, refund.categoryId)
        assertEquals("PFAND", deposit.categoryName)
        val category = assertNotNull(write { categories.byName("PFAND") })
        assertEquals(category.id, deposit.categoryId)
        assertEquals("Deposit", category.enName)
        assertEquals("押金", category.chName)
        assertEquals("System deposit (Pfand) articles", category.description)
        assertTrue(category.isActive)
        assertEquals("999.98000", category.sortPosition.toPlainString())
        assertEquals("EVERYWHERE", category.visibility)
    }

    @Test
    fun `a deposit with five decimals is stored rounded to four on both products`() {
        val type = type("T", "0.12345")
        write { backing.seed(type) }
        assertEquals("0.1235", assertNotNull(deposit(type.id)).price.toPlainString())
        assertEquals("0.1235", assertNotNull(returned(type.id)).price.toPlainString())
    }

    @Test
    fun `two types share one PFAND category`() {
        val first = type("A")
        val second = type("B")
        write {
            backing.seed(first)
            backing.seed(second)
        }
        assertEquals(1, write { categories.all(true) }.count { it.name == "PFAND" })
        assertEquals(assertNotNull(deposit(first.id)).categoryId, assertNotNull(deposit(second.id)).categoryId)
    }

    @Test
    fun `an existing PFAND category is reused`() {
        val existing =
            write {
                categories.create(ProductCategoryDraft(null, "PFAND", null, null, null, true, Decimal.parse("999.98"), "EVERYWHERE"))
            }
        val type = type("A")
        write { backing.seed(type) }
        assertEquals(existing.id, assertNotNull(deposit(type.id)).categoryId)
        assertEquals(1, write { categories.all(true) }.count { it.name == "PFAND" })
    }

    @Test
    fun `sync reprices renames and propagates isActive for exactly this type's two products`() {
        val first = type("Old", "0.25")
        val other = type("Other", "0.10")
        write {
            backing.seed(first)
            backing.seed(other)
        }
        val otherDeposit = assertNotNull(deposit(other.id))
        val otherReturn = assertNotNull(returned(other.id))

        at(12)
        write { backing.sync(first.copy(name = "New", depositValue = Decimal.parse("0.15"), isActive = false)) }

        val deposit = assertNotNull(deposit(first.id))
        assertEquals("New Pfand", deposit.name)
        assertEquals("0.1500", deposit.price.toPlainString())
        assertFalse(deposit.isActive)
        assertEquals(clock, deposit.updatedAt)
        val refund = assertNotNull(returned(first.id))
        assertEquals("New Rückgabe", refund.name)
        assertEquals("0.1500", refund.price.toPlainString())
        assertFalse(refund.isActive)
        assertEquals(clock, refund.updatedAt)

        assertEquals(otherDeposit, deposit(other.id))
        assertEquals(otherReturn, returned(other.id))

        at(14)
        write { backing.sync(first.copy(name = "New", depositValue = Decimal.parse("0.15"), isActive = true)) }
        assertTrue(assertNotNull(deposit(first.id)).isActive)
        assertTrue(assertNotNull(returned(first.id)).isActive)
    }

    @Test
    fun `sync updates the lowest-id backing row`() {
        val type = type("T")
        write { backing.seed(type) }
        val lowest = assertNotNull(deposit(type.id))
        // A second deposit row for the same type, inserted after the first.
        val extra = write { products.create(extraChange(lowest.categoryId, type.id)) }
        write {
            engine.driver.execute(null, "UPDATE product SET is_deposit = TRUE WHERE id = ?", 1) { bindLong(0, extra.id) }
        }
        // Touch the first row so a heap-order read would not return it first on PostgreSQL.
        write { products.deactivate(lowest.id) }
        write { products.update(lowest.id, extraChange(lowest.categoryId, type.id, number = "PFAND-${type.id}", name = lowest.name)) }

        at(12)
        write { backing.sync(type.copy(name = "Renamed")) }

        assertEquals("Renamed Pfand", assertNotNull(write { products.findById(lowest.id) }).name)
        assertEquals("Extra", assertNotNull(write { products.findById(extra.id) }).name)
    }

    @Test
    fun `deactivate deactivates both and stamps updated_at`() {
        val type = type("T")
        write { backing.seed(type) }
        at(13)
        write { backing.deactivate(type.id) }
        val deposit = assertNotNull(deposit(type.id))
        val refund = assertNotNull(returned(type.id))
        assertFalse(deposit.isActive)
        assertFalse(refund.isActive)
        assertEquals(clock, deposit.updatedAt)
        assertEquals(clock, refund.updatedAt)
    }

    @Test
    fun `a type without backing products is a no-op for sync and deactivate`() {
        val type = type("Bare")
        write {
            backing.sync(type)
            backing.deactivate(type.id)
        }
        assertNull(deposit(type.id))
        assertNull(returned(type.id))
    }

    private fun extraChange(
        categoryId: Int,
        pfandTypeId: Long,
        number: String = "EXTRA-$pfandTypeId",
        name: String = "Extra",
    ) = org.example.project.features.product.domain.models.ProductChange(
        productNumber = number,
        name = name,
        enName = null,
        chName = null,
        description = null,
        price = Decimal.parse("1.00"),
        categoryId = categoryId,
        productType = ProductType.OTHERS,
        isActive = true,
        allowCustomPrice = false,
        imageUrl = null,
        pfandTypeId = pfandTypeId,
    )
}
