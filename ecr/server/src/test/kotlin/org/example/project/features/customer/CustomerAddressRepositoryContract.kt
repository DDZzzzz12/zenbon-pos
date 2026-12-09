package org.example.project.features.customer

import kotlinx.coroutines.runBlocking
import kotlinx.datetime.LocalDateTime
import org.example.project.db.DatabaseEngine
import org.example.project.db.DbErrorKind
import org.example.project.db.EcrTestSeeds
import org.example.project.features.customer.data.repository.CustomerAddressRepositoryImpl
import org.example.project.features.customer.domain.models.CustomerAddressRecord
import org.example.project.features.customer.domain.models.NewCustomerAddress
import org.example.project.features.customer.domain.repository.CustomerAddressRepository
import org.example.project.money.Decimal
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import java.util.UUID
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Behaviour [CustomerAddressRepositoryImpl] must show on every engine; each call runs in the engine's write transaction. */
abstract class CustomerAddressRepositoryContract {
    abstract fun newEngine(): DatabaseEngine

    /** Cleanup that must run once the engine is closed (deleting a database file). */
    protected open fun afterEngineClosed() = Unit

    protected lateinit var engine: DatabaseEngine
    private lateinit var repository: CustomerAddressRepository
    private lateinit var customerId: UUID

    /** The repository's clock; tests move it to order creations. */
    private var clock = LocalDateTime(2030, 1, 1, 10, 0, 0, 0)

    @BeforeEach
    fun setUpContract() {
        engine = newEngine()
        clock = LocalDateTime(2030, 1, 1, 10, 0, 0, 0)
        repository = CustomerAddressRepositoryImpl(engine) { clock }
        customerId = write { EcrTestSeeds.customer(engine.driver) }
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

    private fun new(
        forCustomer: UUID = customerId,
        type: String = "delivery",
        isDefault: Boolean = false,
        street: String = "Hauptstr.",
        apartment: String? = null,
        state: String? = null,
        latitude: Decimal? = null,
        longitude: Decimal? = null,
    ) = NewCustomerAddress(
        customerId = forCustomer,
        addressType = type,
        isDefault = isDefault,
        street = street,
        houseNumber = "12a",
        apartment = apartment,
        postalCode = "10115",
        city = "Berlin",
        state = state,
        country = "Germany",
        additionalInfo = "Ring twice",
        latitude = latitude,
        longitude = longitude,
    )

    private fun add(address: NewCustomerAddress): CustomerAddressRecord = write { repository.create(address) }

    @Test
    fun `create round-trips every field and prints coordinates at scale 8`() {
        at(30)
        val created =
            add(
                new(
                    type = "billing",
                    isDefault = true,
                    apartment = "3. OG",
                    state = "Berlin",
                    latitude = Decimal.parse("52.52"),
                    longitude = Decimal.parse("13.405"),
                ),
            )
        val read = write { repository.listByCustomer(customerId, null) }.single()
        assertEquals(created, read)
        assertEquals(customerId, read.customerId)
        assertEquals("billing", read.addressType)
        assertTrue(read.isDefault)
        assertEquals("Hauptstr.", read.street)
        assertEquals("12a", read.houseNumber)
        assertEquals("3. OG", read.apartment)
        assertEquals("10115", read.postalCode)
        assertEquals("Berlin", read.city)
        assertEquals("Berlin", read.state)
        assertEquals("Germany", read.country)
        assertEquals("Ring twice", read.additionalInfo)
        assertEquals("52.52000000", read.latitude?.toPlainString())
        assertEquals("13.40500000", read.longitude?.toPlainString())
        assertEquals(0, read.latitude?.compareTo(Decimal.parse("52.52")))
        assertEquals(0, read.longitude?.compareTo(Decimal.parse("13.405")))
        assertEquals(clock, read.createdAt)
        assertEquals(clock, read.updatedAt)
    }

    @Test
    fun `no coordinates stay null`() {
        val read = add(new())
        assertNull(read.latitude)
        assertNull(read.longitude)
        assertNull(read.apartment)
        assertNull(read.state)
    }

    @Test
    fun `formatted and short address match the entity formatting`() {
        val plain = add(new())
        assertEquals("Hauptstr. 12a, 10115 Berlin, Germany", plain.formattedAddress)
        assertEquals("Hauptstr. 12a, Berlin", plain.shortAddress)
        val full = add(new(apartment = "3. OG", state = "Berlin"))
        assertEquals("Hauptstr. 12a, 3. OG, 10115 Berlin, Berlin, Germany", full.formattedAddress)
        assertEquals("Hauptstr. 12a, Berlin", full.shortAddress)
    }

    @Test
    fun `findById returns the address and null for an unknown id`() {
        val created = add(new(latitude = Decimal.parse("0"), longitude = Decimal.parse("13.405")))
        assertEquals(created, write { repository.findById(created.id) })
        assertEquals("0.00000000", write { repository.findById(created.id) }?.latitude?.toPlainString())
        assertNull(write { repository.findById(UUID.randomUUID()) })
    }

    @Test
    fun `findByIds returns the known ids in creation order and ignores an unknown one`() {
        // B is inserted first but created later: creation order decides, not insertion or argument order.
        at(2)
        val b = add(new(street = "B"))
        at(1)
        val a = add(new(street = "A"))
        at(3)
        add(new(street = "C"))
        val found = write { repository.findByIds(listOf(b.id, a.id, b.id, UUID.randomUUID())) }
        assertEquals(listOf("A", "B"), found.map { it.street })
        assertEquals(listOf(a, b), found)
    }

    @Test
    fun `findByIds with no ids is empty`() {
        add(new())
        assertTrue(write { repository.findByIds(emptyList()) }.isEmpty())
    }

    @Test
    fun `listByCustomer filters by type and keeps creation order`() {
        at(1)
        add(new(type = "delivery", street = "A"))
        at(2)
        add(new(type = "billing", street = "B"))
        at(3)
        add(new(type = "delivery", street = "C"))
        val other = write { EcrTestSeeds.customer(engine.driver) }
        at(4)
        add(new(forCustomer = other, street = "Z"))
        assertEquals(listOf("A", "B", "C"), write { repository.listByCustomer(customerId, null) }.map { it.street })
        assertEquals(listOf("A", "C"), write { repository.listByCustomer(customerId, "delivery") }.map { it.street })
        assertEquals(listOf("Z"), write { repository.listByCustomer(other, null) }.map { it.street })
        assertTrue(write { repository.listByCustomer(customerId, "shipping") }.isEmpty())
    }

    @Test
    fun `listAll pages in creation order`() {
        at(1)
        add(new(street = "A"))
        at(2)
        add(new(street = "B"))
        at(3)
        add(new(street = "C"))
        assertEquals(listOf("B", "C"), write { repository.listAll(limit = 2, offset = 1) }.map { it.street })
        assertEquals(3, write { repository.listAll(10, 0) }.size)
    }

    @Test
    fun `clearDefaults clears one customer and leaves another customer's default alone`() {
        val other = write { EcrTestSeeds.customer(engine.driver) }
        add(new(isDefault = true, street = "A"))
        add(new(forCustomer = other, isDefault = true, street = "Z"))
        assertEquals(1, write { repository.clearDefaults(customerId) })
        assertTrue(write { repository.listByCustomer(customerId, null) }.none { it.isDefault })
        assertTrue(write { repository.listByCustomer(other, null) }.single().isDefault)
        assertEquals(0, write { repository.clearDefaults(customerId) })
    }

    @Test
    fun `an unknown customer is a foreign key violation`() {
        val failure = assertFailsWith<Throwable> { add(new(forCustomer = UUID.randomUUID())) }
        assertEquals(DbErrorKind.FOREIGN_KEY_VIOLATION, engine.errors.kindOf(failure))
    }
}
