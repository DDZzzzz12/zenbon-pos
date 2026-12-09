package org.example.project.features.terminal

import kotlinx.coroutines.runBlocking
import kotlinx.datetime.LocalDateTime
import org.example.project.core.domain.enums.terminal.ClientKind
import org.example.project.db.DatabaseEngine
import org.example.project.db.DbErrorKind
import org.example.project.features.terminal.data.repository.TerminalRepositoryImpl
import org.example.project.features.terminal.domain.models.TerminalBinding
import org.example.project.features.terminal.domain.repository.TerminalRepository
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Behaviour [TerminalRepositoryImpl] must show on every engine. Subclasses supply a fresh, empty database
 * with the platform schema per test through [newEngine]. Shops and hand-made terminals are seeded by raw SQL.
 */
abstract class TerminalRepositoryContract {
    abstract fun newEngine(): DatabaseEngine

    /** Cleanup that must run once the engine is closed (deleting a database file). */
    protected open fun afterEngineClosed() = Unit

    protected lateinit var engine: DatabaseEngine
    protected lateinit var repository: TerminalRepository

    @BeforeEach
    fun setUpContract() {
        engine = newEngine()
        repository = TerminalRepositoryImpl(engine)
    }

    @AfterEach
    fun closeEngine() {
        engine.close()
        afterEngineClosed()
    }

    protected fun <T> write(block: () -> T): T = runBlocking { engine.transactor.run(write = true, block = block) }

    private fun exec(sql: String) = write { engine.driver.execute(null, sql, 0) }

    private fun insertShop(id: Long) =
        exec(
            "INSERT INTO shop_info (shop_id, shop_name, shop_address, shop_city, zip_code, shop_country, shop_phone, create_at) " +
                "VALUES ($id, 'Shop $id', 'Street 1', 'Berlin', 10115, 'DE', '030', '2026-11-05T08:00:00.000000')",
        )

    private fun insertRawTerminal(clientId: String) =
        exec("INSERT INTO terminals (terminal_id, registered_at, last_seen_at) VALUES ('$clientId', '$OLD', '$OLD')")

    /** Puts [id]'s last_seen_at far in the past, so a bump (or its absence) is visible. */
    private fun ageLastSeen(id: Long) = exec("UPDATE terminals SET last_seen_at = '$OLD' WHERE id = $id")

    private fun binding(
        deviceId: String = "device-b",
        model: String? = null,
        brand: String? = null,
        clientKind: ClientKind = ClientKind.NATIVE,
    ) = TerminalBinding(
        deviceId = deviceId,
        model = model,
        brand = brand,
        serialNr = null,
        swVersion = null,
        deviceTokenHash = "hash-$deviceId",
        tokenExpiresAt = EXPIRY,
        clientKind = clientKind,
    )

    @Test
    fun `create registers a device-bound terminal with the defaults`() {
        val created = write { repository.create("device-1", "Tab A8", "Android", "SN1", "1.2.3") }

        assertEquals("device-1", created.deviceId)
        assertEquals("TER-001", created.clientId)
        assertNull(created.name)
        assertEquals("Tab A8", created.terminalModel)
        assertEquals("Android", created.terminalBrand)
        assertEquals("SN1", created.terminalSerialNr)
        assertEquals("1.2.3", created.terminalSwVersion)
        assertEquals("POS-KMP", created.terminalSwBrand)
        assertTrue(created.isActive)
        assertFalse(created.tseClientRegistered)
        assertEquals("CASHIER", created.role)
        assertEquals("NATIVE", created.clientKind)
        assertTrue(created.fiscal)
        assertNull(created.deviceTokenHash)
        assertNull(created.boundAt)
        assertEquals(created.registeredAt, created.lastSeenAt)
        assertTrue(created.registeredAt > OLD_TIME)
        assertEquals(created, write { repository.findById(created.id) })
        assertEquals(created, write { repository.findByDeviceId("device-1") })
    }

    @Test
    fun `createUnbound has no device, takes role and fiscal, and names itself after its id`() {
        val unnamed = write { repository.createUnbound(null, "ORDER_STATION", false) }
        val named = write { repository.createUnbound("Bar", "CASHIER", true) }

        assertNull(unnamed.deviceId)
        assertEquals("TER-001", unnamed.clientId)
        assertEquals("TER-001", unnamed.name)
        assertEquals("ORDER_STATION", unnamed.role)
        assertFalse(unnamed.fiscal)
        assertTrue(unnamed.isActive)
        assertEquals("POS-KMP", unnamed.terminalSwBrand)
        assertEquals(unnamed.registeredAt, unnamed.lastSeenAt)
        assertEquals("TER-002", named.clientId)
        assertEquals("Bar", named.name)
        assertTrue(named.fiscal)
    }

    @Test
    fun `client ids count up past the highest TER id and ignore others`() {
        assertEquals(1, write { repository.getNextTerminalNumber() })
        assertEquals("TER-001", write { repository.createUnbound(null, "CASHIER", true) }.clientId)
        assertEquals("TER-002", write { repository.create("device-2", null, null, null, null) }.clientId)
        insertRawTerminal("TER-010")
        insertRawTerminal("X-5")
        insertRawTerminal("TER-abc")

        assertEquals(11, write { repository.getNextTerminalNumber() })
        assertEquals("TER-011", write { repository.createUnbound(null, "CASHIER", true) }.clientId)
    }

    @Test
    fun `a new terminal belongs to no shop while none exists, else to the lowest shop id`() {
        assertNull(write { repository.create("device-1", null, null, null, null) }.shopInfoId)
        insertShop(3)
        insertShop(2)

        assertEquals(2L, write { repository.create("device-2", null, null, null, null) }.shopInfoId)
        assertEquals(2L, write { repository.createUnbound(null, "CASHIER", true) }.shopInfoId)
    }

    @Test
    fun `a second terminal on one device id is a unique violation`() {
        write { repository.create("device-1", null, null, null, null) }

        val failure = assertFailsWith<Throwable> { write { repository.create("device-1", null, null, null, null) } }

        assertEquals(DbErrorKind.UNIQUE_VIOLATION, engine.errors.kindOf(failure))
    }

    @Test
    fun `update changes only the non-null fields and bumps last_seen_at`() {
        val created = write { repository.create("device-1", "M1", "B1", "S1", "1.0") }
        ageLastSeen(created.id)

        val updated = write { repository.update(created.id, model = "M2", brand = null, serialNr = null, swVersion = "2.0") }

        assertNotNull(updated)
        assertEquals("M2", updated.terminalModel)
        assertEquals("B1", updated.terminalBrand)
        assertEquals("S1", updated.terminalSerialNr)
        assertEquals("2.0", updated.terminalSwVersion)
        assertTrue(updated.lastSeenAt > OLD_TIME)
        assertEquals(created.registeredAt, updated.registeredAt)
        assertNull(write { repository.update(9_999L, "M", null, null, null) })
    }

    @Test
    fun `updateLastSeen bumps a known device and refuses an unknown one`() {
        val created = write { repository.create("device-1", null, null, null, null) }
        ageLastSeen(created.id)

        write { repository.updateLastSeen("device-1") }

        assertTrue(write { repository.findById(created.id) }!!.lastSeenAt > OLD_TIME)
        val failure = assertFailsWith<NoSuchElementException> { write { repository.updateLastSeen("nope") } }
        assertEquals("Terminal not found: nope", failure.message)
    }

    @Test
    fun `deactivate and reactivate flip is_active, leave last_seen_at alone and refuse an unknown id`() {
        val created = write { repository.create("device-1", null, null, null, null) }
        ageLastSeen(created.id)

        write { repository.deactivate(created.id) }
        val deactivated = write { repository.findById(created.id) }!!
        assertFalse(deactivated.isActive)
        assertEquals(OLD_TIME, deactivated.lastSeenAt)
        assertEquals(emptyList(), write { repository.getActive() })

        write { repository.reactivate(created.id) }
        val reactivated = write { repository.findById(created.id) }!!
        assertTrue(reactivated.isActive)
        assertEquals(OLD_TIME, reactivated.lastSeenAt)

        assertEquals("Terminal not found: 9999", assertFailsWith<NoSuchElementException> { write { repository.deactivate(9_999L) } }.message)
        assertEquals("Terminal not found: 9999", assertFailsWith<NoSuchElementException> { write { repository.reactivate(9_999L) } }.message)
    }

    @Test
    fun `updateDetails keeps null fields, trims, clears blanks and writes the role as given`() {
        val created = write { repository.createUnbound("Bar", "CASHIER", true) }
        write { repository.updateDetails(created.id, name = null, location = "  Hall  ", role = null) }
        val withLocation = write { repository.findById(created.id) }!!
        assertEquals("Bar", withLocation.name)
        assertEquals("Hall", withLocation.location)
        assertEquals("CASHIER", withLocation.role)

        write { repository.updateDetails(created.id, name = "   ", location = "", role = "ORDER_STATION") }
        val cleared = write { repository.findById(created.id) }!!
        assertNull(cleared.name)
        assertNull(cleared.location)
        assertEquals("ORDER_STATION", cleared.role)
        assertTrue(cleared.fiscal)
    }

    @Test
    fun `bindDevice overwrites the binding, activates and keeps hardware the device did not announce`() {
        val created = write { repository.create("device-a", "M1", "B1", "S1", "1.0") }
        write { repository.deactivate(created.id) }
        ageLastSeen(created.id)

        val bound = write { repository.bindDevice(created.id, binding("device-b", model = "M2", clientKind = ClientKind.BROWSER)) }

        assertEquals("device-b", bound.deviceId)
        assertEquals("M2", bound.terminalModel)
        assertEquals("B1", bound.terminalBrand)
        assertEquals("S1", bound.terminalSerialNr)
        assertEquals("1.0", bound.terminalSwVersion)
        assertEquals("hash-device-b", bound.deviceTokenHash)
        assertEquals(EXPIRY, bound.deviceTokenExpiresAt)
        assertNotNull(bound.boundAt)
        assertEquals(bound.boundAt, bound.lastSeenAt)
        assertTrue(bound.lastSeenAt > OLD_TIME)
        assertTrue(bound.isActive)
        assertEquals("BROWSER", bound.clientKind)
        assertEquals(bound, write { repository.findByDeviceTokenHash("hash-device-b") })
        assertNull(write { repository.findByDeviceId("device-a") })
        assertFailsWith<NoSuchElementException> { write { repository.bindDevice(9_999L, binding("device-c")) } }
    }

    @Test
    fun `clearBinding drops device, token and bound_at`() {
        val created = write { repository.createUnbound(null, "CASHIER", true) }
        write { repository.bindDevice(created.id, binding("device-b")) }

        write { repository.clearBinding(created.id) }

        val cleared = write { repository.findById(created.id) }!!
        assertNull(cleared.deviceId)
        assertNull(cleared.deviceTokenHash)
        assertNull(cleared.deviceTokenExpiresAt)
        assertNull(cleared.boundAt)
        assertTrue(cleared.isActive)
        assertNull(write { repository.findByDeviceTokenHash("hash-device-b") })
    }

    @Test
    fun `findBoundBrowserTerminals lists only bound browser terminals, by id`() {
        val browserA = write { repository.createUnbound(null, "CASHIER", true) }
        val native = write { repository.createUnbound(null, "CASHIER", true) }
        val browserB = write { repository.createUnbound(null, "CASHIER", true) }
        val unboundBrowser = write { repository.createUnbound(null, "CASHIER", true) }
        write {
            repository.bindDevice(browserB.id, binding("device-b2", clientKind = ClientKind.BROWSER))
            repository.bindDevice(browserA.id, binding("device-b1", clientKind = ClientKind.BROWSER))
            repository.bindDevice(native.id, binding("device-n"))
            repository.bindDevice(unboundBrowser.id, binding("device-b3", clientKind = ClientKind.BROWSER))
            repository.clearBinding(unboundBrowser.id)
        }

        assertEquals(listOf(browserA.id, browserB.id), write { repository.findBoundBrowserTerminals() }.map { it.id })
    }

    @Test
    fun `getAll and getActive are ordered by id`() {
        val first = write { repository.create("device-1", null, null, null, null) }
        val second = write { repository.createUnbound(null, "CASHIER", true) }
        val third = write { repository.create("device-3", null, null, null, null) }
        write { repository.deactivate(second.id) }

        assertEquals(listOf(first.id, second.id, third.id), write { repository.getAll() }.map { it.id })
        assertEquals(listOf(first.id, third.id), write { repository.getActive() }.map { it.id })
    }

    @Test
    fun `setTseClientRegistered sets one flag and clearAllTseClientRegistered counts what it cleared`() {
        val a = write { repository.createUnbound(null, "CASHIER", true) }
        val b = write { repository.createUnbound(null, "CASHIER", true) }
        write { repository.createUnbound(null, "CASHIER", true) }

        write {
            repository.setTseClientRegistered(a.id, true)
            repository.setTseClientRegistered(b.id, true)
            repository.setTseClientRegistered(b.id, false)
        }
        assertTrue(write { repository.findById(a.id) }!!.tseClientRegistered)
        assertFalse(write { repository.findById(b.id) }!!.tseClientRegistered)

        write { repository.setTseClientRegistered(b.id, true) }
        assertEquals(2, write { repository.clearAllTseClientRegistered() })
        assertEquals(0, write { repository.clearAllTseClientRegistered() })
        assertTrue(write { repository.getAll() }.none { it.tseClientRegistered })
    }

    @Test
    fun `findClientIdsByDeviceIds maps bound devices to their client ids`() {
        assertEquals(emptyMap(), write { repository.findClientIdsByDeviceIds(emptyList()) })
        write {
            repository.create("device-1", null, null, null, null)
            repository.create("device-2", null, null, null, null)
        }

        assertEquals(
            mapOf("device-1" to "TER-001", "device-2" to "TER-002"),
            write { repository.findClientIdsByDeviceIds(listOf("device-1", "device-2", "device-x")) },
        )
    }

    @Test
    fun `unknown keys find nothing`() {
        assertNull(write { repository.findById(1L) })
        assertNull(write { repository.findByDeviceId("device-1") })
        assertNull(write { repository.findByDeviceTokenHash("hash") })
        assertEquals(emptyList(), write { repository.getAll() })
        assertNotEquals(0, write { repository.getNextTerminalNumber() })
    }

    protected companion object {
        const val OLD = "2020-01-01T00:00:00.000000"
        val OLD_TIME = LocalDateTime(2020, 1, 1, 0, 0, 0, 0)
        val EXPIRY = LocalDateTime(2027, 2, 3, 4, 5, 6, 0)
    }
}
