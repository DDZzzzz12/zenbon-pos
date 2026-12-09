package org.example.project.features.setup

import kotlinx.coroutines.runBlocking
import org.example.project.core.domain.dto.setup.ShopInfoDto
import org.example.project.db.DatabaseEngine
import org.example.project.db.DbErrorKind
import org.example.project.features.setup.data.repository.ShopInfoRepositoryImpl
import org.example.project.features.setup.domain.repository.ShopInfoRepository
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Behaviour [ShopInfoRepositoryImpl] must show on every engine. Subclasses supply a fresh, empty database
 * with the platform schema per test through [newEngine]. Every call runs inside the engine's own write
 * transaction, as the services run it.
 */
abstract class ShopInfoRepositoryContract {
    abstract fun newEngine(): DatabaseEngine

    /** Cleanup that must run once the engine is closed (deleting a database file). */
    protected open fun afterEngineClosed() = Unit

    protected lateinit var engine: DatabaseEngine
    protected lateinit var repository: ShopInfoRepository

    @BeforeEach
    fun setUpContract() {
        engine = newEngine()
        repository = ShopInfoRepositoryImpl(engine)
    }

    @AfterEach
    fun closeEngine() {
        engine.close()
        afterEngineClosed()
    }

    protected fun <T> write(block: () -> T): T = runBlocking { engine.transactor.run(write = true, block = block) }

    private fun request(
        name: String = "Cafe",
        city: String = "Berlin",
        country: String = "DE",
        timezone: String = "Europe/Berlin",
    ) = ShopInfoDto.CreateShopInfoRequestDto(
        shopName = name,
        companyName = "Cafe GmbH",
        shopAddress = "Street 1",
        shopCity = city,
        zipCode = 10115,
        shopCountry = country,
        shopPhone = "030 123",
        shopTaxNumber = "12/345/67890",
        ustIdNr = "DE123456789",
        shopBankName = "Bank",
        shopBankBic = "BELADEBE",
        shopBankIBAN = "DE89370400440532013000",
        shopEmail = "cafe@example.com",
        shopTimezone = timezone,
        shopWebsite = "https://cafe.example.com",
    )

    @Test
    fun `create then findById returns every field and the column defaults`() {
        val created = write { repository.create(request(timezone = "Europe/Vienna")) }
        val found = write { repository.findById(created.shopId) }

        assertNotNull(found)
        assertEquals(created, found)
        assertEquals("Cafe", found.shopName)
        assertEquals("Cafe GmbH", found.companyName)
        assertEquals("Street 1", found.shopAddress)
        assertEquals("Berlin", found.shopCity)
        assertEquals(10115, found.zipCode)
        assertEquals("DE", found.shopCountry)
        assertEquals("030 123", found.shopPhone)
        assertEquals("12/345/67890", found.shopTaxNumber)
        assertEquals("DE123456789", found.ustIdNr)
        assertEquals("Bank", found.shopBankName)
        assertEquals("BELADEBE", found.shopBankBic)
        assertEquals("DE89370400440532013000", found.shopBankIBAN)
        assertEquals("cafe@example.com", found.shopEmail)
        assertEquals("Europe/Vienna", found.shopTimezone)
        assertEquals("https://cafe.example.com", found.shopWebsite)
        assertTrue(found.restaurantMode)
        assertFalse(found.kioskMode)
        assertNull(found.logoUrl)
    }

    @Test
    fun `create validates the request`() {
        assertFailsWith<IllegalArgumentException> { write { repository.create(request(name = " ")) } }
    }

    @Test
    fun `ids increase and first returns the lowest id`() {
        val a = write { repository.create(request(name = "A")) }
        val b = write { repository.create(request(name = "B")) }
        val c = write { repository.create(request(name = "C")) }

        assertTrue(a.shopId < b.shopId && b.shopId < c.shopId)
        assertEquals(a.shopId, write { repository.first() }?.shopId)
    }

    @Test
    fun `first on an empty table is null`() {
        assertNull(write { repository.first() })
    }

    @Test
    fun `findAll is newest first`() {
        val a = write { repository.create(request(name = "A")) }
        engine.driver.execute(null, "UPDATE shop_info SET create_at = '2026-01-01 00:00:00' WHERE shop_id = ${a.shopId}", 0)
        val b = write { repository.create(request(name = "B")) }
        engine.driver.execute(null, "UPDATE shop_info SET create_at = '2026-03-01 00:00:00' WHERE shop_id = ${b.shopId}", 0)
        val c = write { repository.create(request(name = "C")) }
        engine.driver.execute(null, "UPDATE shop_info SET create_at = '2026-02-01 00:00:00' WHERE shop_id = ${c.shopId}", 0)

        assertEquals(listOf(b.shopId, c.shopId, a.shopId), write { repository.findAll() }.map { it.shopId })
    }

    @Test
    fun `name search is case-insensitive`() {
        write {
            repository.create(request(name = "Café Nord"))
            repository.create(request(name = "CAFE"))
            repository.create(request(name = "Bistro"))
        }

        assertEquals(setOf("CAFE", "Café Nord"), write { repository.findByNameContaining("caf") }.map { it.shopName }.toSet())
        assertEquals(listOf("Bistro"), write { repository.findByNameContaining("BIS") }.map { it.shopName })
    }

    @Test
    fun `a percent sign in the name search is not escaped and matches every shop, as before`() {
        write {
            repository.create(request(name = "Cafe"))
            repository.create(request(name = "Bistro"))
        }

        assertEquals(listOf("Bistro", "Cafe"), write { repository.findByNameContaining("%") }.map { it.shopName })
    }

    @Test
    fun `city and country filters are exact and ordered by name`() {
        write {
            repository.create(request(name = "B", city = "Berlin", country = "DE"))
            repository.create(request(name = "A", city = "Berlin", country = "AT"))
            repository.create(request(name = "C", city = "Wien", country = "AT"))
        }

        assertEquals(listOf("A", "B"), write { repository.findByCity("Berlin") }.map { it.shopName })
        assertTrue(write { repository.findByCity("berlin") }.isEmpty())
        assertEquals(listOf("A", "C"), write { repository.findByCountry("AT") }.map { it.shopName })
    }

    @Test
    fun `update with only the phone changes only the phone`() {
        val created = write { repository.create(request()) }

        val updated = write { repository.update(created.shopId, ShopInfoDto.UpdateShopInfoRequestDto(shopPhone = "999")) }

        assertEquals(created.copy(shopPhone = "999"), updated)
        assertEquals(updated, write { repository.findById(created.shopId) })
    }

    @Test
    fun `update changes modes and a blank logo clears it`() {
        val created = write { repository.create(request()) }

        val withLogo =
            write {
                repository.update(
                    created.shopId,
                    ShopInfoDto.UpdateShopInfoRequestDto(logoUrl = "/logo.png", restaurantMode = false, kioskMode = true, zipCode = 20095),
                )
            }
        assertNotNull(withLogo)
        assertEquals("/logo.png", withLogo.logoUrl)
        assertFalse(withLogo.restaurantMode)
        assertTrue(withLogo.kioskMode)
        assertEquals(20095, withLogo.zipCode)

        val cleared = write { repository.update(created.shopId, ShopInfoDto.UpdateShopInfoRequestDto(logoUrl = "")) }
        assertNull(cleared?.logoUrl)
    }

    @Test
    fun `update of an unknown id is null`() {
        assertNull(write { repository.update(99, ShopInfoDto.UpdateShopInfoRequestDto(shopPhone = "1")) })
    }

    @Test
    fun `delete removes the shop and an unknown id is an IllegalArgumentException`() {
        val created = write { repository.create(request()) }

        write { repository.delete(created.shopId) }

        assertNull(write { repository.findById(created.shopId) })
        assertFailsWith<IllegalArgumentException> { write { repository.delete(created.shopId) } }
    }

    @Test
    fun `deleting a shop that has configuration is a foreign key violation`() {
        val created = write { repository.create(request()) }
        engine.driver.execute(
            null,
            "INSERT INTO shop_configuration (shop_id, \"key\", \"value\") VALUES (${created.shopId}, 'k', '{}')",
            0,
        )

        val failure = assertFailsWith<Throwable> { write { repository.delete(created.shopId) } }

        assertEquals(DbErrorKind.FOREIGN_KEY_VIOLATION, engine.errors.kindOf(failure))
    }

    @Test
    fun `deleteAll removes every shop and reports how many`() {
        write { repository.create(request(name = "A")) }
        write { repository.create(request(name = "B")) }

        assertEquals(2, write { repository.deleteAll() })

        assertEquals(0L, write { repository.count() })
        assertEquals(0, write { repository.deleteAll() })
    }

    @Test
    fun `count and exists`() {
        assertEquals(0L, write { repository.count() })
        val created = write { repository.create(request()) }

        assertEquals(1L, write { repository.count() })
        assertTrue(write { repository.exists(created.shopId) })
        assertFalse(write { repository.exists(created.shopId + 1) })
    }
}
