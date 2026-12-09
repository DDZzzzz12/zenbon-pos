package org.example.project.features.customer

import kotlinx.coroutines.runBlocking
import kotlinx.datetime.LocalDateTime
import org.example.project.db.DatabaseEngine
import org.example.project.db.DbErrorKind
import org.example.project.features.customer.data.repository.CustomerRepositoryImpl
import org.example.project.features.customer.domain.models.CustomerRecord
import org.example.project.features.customer.domain.models.NewCustomer
import org.example.project.features.customer.domain.repository.CustomerRepository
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

/** Behaviour [CustomerRepositoryImpl] must show on every engine; each call runs in the engine's write transaction. */
abstract class CustomerRepositoryContract {
    abstract fun newEngine(): DatabaseEngine

    /** Cleanup that must run once the engine is closed (deleting a database file). */
    protected open fun afterEngineClosed() = Unit

    protected lateinit var engine: DatabaseEngine
    private lateinit var repository: CustomerRepository

    /** The repository's clock; tests move it to order creations. */
    private var clock = LocalDateTime(2030, 1, 1, 10, 0, 0, 0)

    @BeforeEach
    fun setUpContract() {
        engine = newEngine()
        clock = LocalDateTime(2030, 1, 1, 10, 0, 0, 0)
        repository = CustomerRepositoryImpl(engine) { clock }
    }

    @AfterEach
    fun closeEngine() {
        engine.close()
        afterEngineClosed()
    }

    private fun <T> write(block: () -> T): T = runBlocking { engine.transactor.run(write = true, block = block) }

    private fun at(minute: Int) {
        clock = LocalDateTime(2030, 1, 1, 10, minute, 0, 123_456_000)
    }

    private fun deactivate(number: String) {
        write { engine.driver.execute(null, "UPDATE customers SET is_active = FALSE WHERE customer_number = '$number'", 0) }
    }

    private fun new(
        number: String,
        first: String = "Anna",
        last: String = "Schmidt",
        email: String? = null,
        phone: String? = null,
    ) = NewCustomer(number, first, last, email, phone, notes = null, marketingConsent = false, dataProcessingConsent = true)

    private fun add(
        number: String,
        first: String = "Anna",
        last: String = "Schmidt",
        email: String? = null,
        phone: String? = null,
    ): CustomerRecord = write { repository.create(new(number, first, last, email, phone)) }

    @Test
    fun `create round-trips every field through findById`() {
        at(30)
        val created =
            write {
                repository.create(
                    NewCustomer(
                        customerNumber = "K-1",
                        firstName = "Max",
                        lastName = "Mustermann",
                        email = "max@example.de",
                        phone = "01711234567",
                        notes = "Stammgast",
                        marketingConsent = true,
                        dataProcessingConsent = false,
                    ),
                )
            }
        val read = assertNotNull(write { repository.findById(created.id) })
        assertEquals(created, read)
        assertEquals("K-1", read.customerNumber)
        assertEquals("Max", read.firstName)
        assertEquals("Mustermann", read.lastName)
        assertEquals("Max Mustermann", read.fullName)
        assertEquals("max@example.de", read.email)
        assertEquals("01711234567", read.phone)
        assertEquals("Stammgast", read.notes)
        assertTrue(read.marketingConsent)
        assertFalse(read.dataProcessingConsent)
        assertNull(read.lastPurchaseAt)
        assertTrue(read.isActive)
        assertEquals(clock, read.createdAt)
        assertEquals(clock, read.updatedAt)
    }

    @Test
    fun `ids are fresh UUIDs and round-trip as UUID`() {
        val a = add("K-1")
        val b = add("K-2")
        assertTrue(a.id != b.id)
        assertEquals(a.id, write { repository.findById(UUID.fromString(a.id.toString())) }?.id)
    }

    @Test
    fun `unknown id finds nothing`() {
        assertNull(write { repository.findById(UUID.randomUUID()) })
    }

    @Test
    fun `duplicate customer number email or phone violates a unique index`() {
        add("K-1", email = "a@x.de", phone = "111")
        for (duplicate in listOf(new("K-1"), new("K-2", email = "a@x.de"), new("K-3", phone = "111"))) {
            val failure = assertFailsWith<Throwable> { write { repository.create(duplicate) } }
            assertEquals(DbErrorKind.UNIQUE_VIOLATION, engine.errors.kindOf(failure))
        }
    }

    @Test
    fun `two customers without an email are allowed`() {
        add("K-1")
        add("K-2")
        assertEquals(2, write { repository.list(10, 0, null, null) }.size)
    }

    @Test
    fun `findByPhone matches the exact phone`() {
        val anna = add("K-1", phone = "0171")
        add("K-2", phone = "0172")
        assertEquals(anna.id, write { repository.findByPhone("0171") }?.id)
        assertNull(write { repository.findByPhone("0173") })
    }

    @Test
    fun `findByIds returns the known ids and ignores an unknown one`() {
        at(1)
        val a = add("K-1")
        at(2)
        val b = add("K-2")
        at(3)
        add("K-3")
        val found = write { repository.findByIds(listOf(b.id, a.id, UUID.randomUUID())) }
        assertEquals(listOf(a.id, b.id), found.map { it.id })
        assertTrue(write { repository.findByIds(emptyList()) }.isEmpty())
    }

    @Test
    fun `list pages in creation order`() {
        at(1)
        add("K-1")
        at(2)
        add("K-2")
        at(3)
        add("K-3")
        at(4)
        add("K-4")
        assertEquals(listOf("K-2", "K-3"), write { repository.list(limit = 2, offset = 1, active = null, search = null) }.map { it.customerNumber })
        assertEquals(listOf("K-1", "K-2", "K-3", "K-4"), write { repository.list(10, 0, null, null) }.map { it.customerNumber })
    }

    @Test
    fun `list filters by active`() {
        add("K-1")
        add("K-2")
        deactivate("K-2")
        assertEquals(listOf("K-1"), write { repository.list(10, 0, active = true, search = null) }.map { it.customerNumber })
        assertEquals(listOf("K-2"), write { repository.list(10, 0, active = false, search = null) }.map { it.customerNumber })
        assertEquals(2, write { repository.list(10, 0, active = null, search = null) }.size)
    }

    @Test
    fun `search matches names and email case-insensitively and phone as a substring`() {
        at(1)
        val mueller = add("K-1", last = "Müller", phone = "0171123")
        at(2)
        val muell = add("K-2", last = "Meier", email = "x@muell.de")
        at(3)
        add("K-3", last = "Schmidt", phone = "0152999")
        // The pattern is lower-cased in Kotlin and the column by lower(); the stored ü is already lower case.
        assertEquals(listOf(mueller.id), write { repository.list(10, 0, null, "MÜLL") }.map { it.id })
        assertEquals(listOf(muell.id), write { repository.list(10, 0, null, "MUELL") }.map { it.id })
        assertEquals(listOf(mueller.id), write { repository.list(10, 0, null, "0171") }.map { it.id })
        assertEquals(listOf(mueller.id), write { repository.list(10, 0, null, "LLER") }.map { it.id })
    }

    @Test
    fun `search finds the first name and customer number`() {
        val anna = add("KN-77", first = "Anna")
        add("K-2", first = "Berta")
        assertEquals(listOf(anna.id), write { repository.list(10, 0, null, "anna") }.map { it.id })
        assertEquals(listOf(anna.id), write { repository.list(10, 0, null, "77") }.map { it.id })
        assertTrue(write { repository.list(10, 0, null, "zzz") }.isEmpty())
    }

    @Test
    fun `search combines with the active filter`() {
        add("K-1", first = "Anna")
        add("K-2", first = "Anneliese")
        deactivate("K-2")
        assertEquals(listOf("K-1"), write { repository.list(10, 0, active = true, search = "ann") }.map { it.customerNumber })
    }

    @Test
    fun `exists checks the three unique fields`() {
        add("K-1", email = "a@x.de", phone = "111")
        assertTrue(write { repository.existsByCustomerNumber("K-1") })
        assertFalse(write { repository.existsByCustomerNumber("K-2") })
        assertTrue(write { repository.existsByEmail("a@x.de") })
        assertFalse(write { repository.existsByEmail("b@x.de") })
        assertTrue(write { repository.existsByPhone("111") })
        assertFalse(write { repository.existsByPhone("222") })
    }
}
