package org.example.project.features.setup

import kotlinx.coroutines.runBlocking
import org.example.project.db.DatabaseEngine
import org.example.project.db.DbErrorKind
import org.example.project.db.EcrTestSeeds
import org.example.project.features.payment.domain.models.VatRecord
import org.example.project.features.setup.data.repository.VatRepositoryImpl
import org.example.project.features.setup.domain.repository.VatRepository
import org.example.project.money.Decimal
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

/** Behaviour [VatRepositoryImpl] must show on every engine; each call runs in the engine's write transaction. */
abstract class VatRepositoryContract {
    abstract fun newEngine(): DatabaseEngine

    /** Cleanup that must run once the engine is closed (deleting a database file). */
    protected open fun afterEngineClosed() = Unit

    protected lateinit var engine: DatabaseEngine
    private lateinit var repository: VatRepository

    @BeforeEach
    fun setUpContract() {
        engine = newEngine()
        repository = VatRepositoryImpl(engine)
    }

    @AfterEach
    fun closeEngine() {
        engine.close()
        afterEngineClosed()
    }

    private fun <T> write(block: () -> T): T = runBlocking { engine.transactor.run(write = true, block = block) }

    private fun add(
        id: String,
        vatClass: String,
        rate: String = "0.19",
    ): VatRecord = write { repository.create(id, vatClass, Decimal.parse(rate)) }

    /** Books one order line at [vatId], with the rows it needs (table, session, product). */
    private fun bookOrderItemAt(vatId: String) =
        write {
            val driver = engine.driver
            val employee = EcrTestSeeds.employee(driver, UUID.randomUUID())
            val table = EcrTestSeeds.rTable(driver, EcrTestSeeds.locationType(driver))
            val session = EcrTestSeeds.tableSession(driver, table, employee)
            val product = EcrTestSeeds.product(driver, EcrTestSeeds.productCategory(driver))
            EcrTestSeeds.orderItem(driver, session, product, vatId)
        }

    private fun assertExactly(
        expected: String,
        actual: Decimal,
    ) {
        assertTrue(Decimal.parse(expected).equalsExact(actual), "expected $expected (exact scale), was $actual")
    }

    @Test
    fun `create round-trips every field through findById`() {
        val created = add("A", "STANDARD_19", "0.19")
        val read = assertNotNull(write { repository.findById("A") })
        assertEquals(created, read)
        assertEquals("A", read.id)
        assertEquals("STANDARD_19", read.vatClass)
        assertExactly("0.1900", read.vatRate)
    }

    @Test
    fun `a rate is stored at scale 4 and compares numerically with its short spelling`() {
        val created = add("V", "SPECIAL", "0.07")
        assertEquals("0.0700", created.vatRate.toPlainString())
        val read = assertNotNull(write { repository.findById("V") })
        assertEquals("0.0700", read.vatRate.toPlainString())
        assertEquals(0, read.vatRate.compareTo(Decimal.parse("0.07")))
    }

    @Test
    fun `a rate with more than four digits is rounded half up`() {
        assertEquals("0.1235", add("R", "ROUNDED", "0.12345").vatRate.toPlainString())
    }

    @Test
    fun `findAll is ordered by class`() {
        add("C", "ZERO", "0")
        add("A", "STANDARD_19", "0.19")
        add("B", "REDUCED_7", "0.07")
        assertEquals(listOf("REDUCED_7", "STANDARD_19", "ZERO"), write { repository.findAll() }.map { it.vatClass })
    }

    @Test
    fun `findByVatClass finds the row and unknown lookups return null`() {
        val created = add("B", "REDUCED_7", "0.07")
        assertEquals(created, write { repository.findByVatClass("REDUCED_7") })
        assertNull(write { repository.findByVatClass("NOPE") })
        assertNull(write { repository.findById("NOPE") })
    }

    @Test
    fun `a duplicate class is a unique violation`() {
        add("A", "STANDARD_19")
        val failure = assertFailsWith<Throwable> { add("X", "STANDARD_19") }
        assertEquals(DbErrorKind.UNIQUE_VIOLATION, engine.errors.kindOf(failure))
    }

    @Test
    fun `a duplicate id is a unique violation`() {
        add("A", "STANDARD_19")
        val failure = assertFailsWith<Throwable> { add("A", "OTHER") }
        assertEquals(DbErrorKind.UNIQUE_VIOLATION, engine.errors.kindOf(failure))
    }

    @Test
    fun `update with only the class keeps the rate`() {
        add("A", "STANDARD_19", "0.19")
        val updated = assertNotNull(write { repository.update("A", vatClass = "RENAMED") })
        assertEquals("RENAMED", updated.vatClass)
        assertExactly("0.1900", updated.vatRate)
        assertEquals(updated, write { repository.findById("A") })
    }

    @Test
    fun `update with only the rate keeps the class`() {
        add("A", "STANDARD_19", "0.19")
        val updated = assertNotNull(write { repository.update("A", vatRate = Decimal.parse("0.16")) })
        assertEquals("STANDARD_19", updated.vatClass)
        assertExactly("0.1600", updated.vatRate)
        assertEquals(updated, write { repository.findById("A") })
    }

    @Test
    fun `update of an unknown id returns null`() {
        assertNull(write { repository.update("NOPE", vatClass = "X", vatRate = Decimal.ONE) })
        assertEquals(0L, write { repository.count() })
    }

    @Test
    fun `update with an equal rate at another scale changes nothing`() {
        val before = add("A", "STANDARD_19", "0.1900")
        val after = assertNotNull(write { repository.update("A", vatRate = Decimal.parse("0.19")) })
        assertEquals(before, after)
        assertExactly("0.1900", after.vatRate)
        assertEquals("STANDARD_19", after.vatClass)
    }

    @Test
    fun `exists, vatClassExists and count see the stored rows`() {
        assertEquals(0L, write { repository.count() })
        add("A", "STANDARD_19")
        add("B", "REDUCED_7", "0.07")
        assertTrue(write { repository.exists("A") })
        assertFalse(write { repository.exists("Z") })
        assertTrue(write { repository.vatClassExists("REDUCED_7") })
        assertFalse(write { repository.vatClassExists("ZERO") })
        assertEquals(2L, write { repository.count() })
    }

    @Test
    fun `canDelete is false once an order item references the row and true otherwise`() {
        write { EcrTestSeeds.vat(engine.driver, "A", "STANDARD_19") }
        add("B", "REDUCED_7", "0.07")
        assertTrue(write { repository.canDelete("A") })
        bookOrderItemAt("A")
        assertFalse(write { repository.canDelete("A") })
        assertTrue(write { repository.canDelete("B") })
    }

    @Test
    fun `canDelete is false when only a bill or a closing references the rate`() {
        add("A", "STANDARD_19")
        add("B", "REDUCED_7", "0.07")
        add("C", "ZERO", "0.00")
        write {
            val driver = engine.driver
            val employee = EcrTestSeeds.employee(driver, UUID.randomUUID())
            val table = EcrTestSeeds.rTable(driver, EcrTestSeeds.locationType(driver))
            val session = EcrTestSeeds.tableSession(driver, table, employee)
            EcrTestSeeds.vatDetail(driver, EcrTestSeeds.bill(driver, session, employee), "A")
            EcrTestSeeds.taxGroup(driver, "B")
        }
        assertFalse(write { repository.canDelete("A") }, "a bill's VAT row references A, no order line does")
        assertFalse(write { repository.canDelete("B") }, "a closing's VAT total references B, no order line does")
        assertTrue(write { repository.canDelete("C") })
    }

    @Test
    fun `delete removes the row and an unknown id returns false`() {
        add("A", "STANDARD_19")
        assertTrue(write { repository.delete("A") })
        assertNull(write { repository.findById("A") })
        assertFalse(write { repository.delete("A") })
    }

    @Test
    fun `setStandardGermanRates on an empty table creates A, B and C`() {
        val rates = write { repository.setStandardGermanRates() }
        assertEquals(listOf("A", "B", "C"), rates.map { it.id })
        assertEquals(listOf("STANDARD_19", "REDUCED_7", "ZERO"), rates.map { it.vatClass })
        assertEquals(listOf("0.1900", "0.0700", "0.0000"), rates.map { it.vatRate.toPlainString() })
        assertEquals(rates, listOf("A", "B", "C").map { write { repository.findById(it) } })
    }

    @Test
    fun `a second setStandardGermanRates creates nothing`() {
        val first = write { repository.setStandardGermanRates() }
        val second = write { repository.setStandardGermanRates() }
        assertEquals(first, second)
        assertEquals(3L, write { repository.count() })
    }

    @Test
    fun `setStandardGermanRates keeps a pre-existing row under a standard id`() {
        add("A", "CUSTOM", "0.16")
        val rates = write { repository.setStandardGermanRates() }
        assertEquals("CUSTOM", rates[0].vatClass)
        assertExactly("0.1600", rates[0].vatRate)
        assertEquals(listOf("A", "B", "C"), rates.map { it.id })
        assertEquals(3L, write { repository.count() })
    }

    @Test
    fun `deleteAll empties the table`() {
        write { repository.setStandardGermanRates() }
        write { repository.deleteAll() }
        assertEquals(0L, write { repository.count() })
    }
}
