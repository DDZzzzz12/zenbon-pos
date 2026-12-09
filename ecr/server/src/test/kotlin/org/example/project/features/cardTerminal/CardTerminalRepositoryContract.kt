package org.example.project.features.cardTerminal

import kotlinx.coroutines.runBlocking
import kotlinx.datetime.LocalDateTime
import org.example.project.db.DatabaseEngine
import org.example.project.db.DbErrorKind
import org.example.project.db.EcrTestSeeds
import org.example.project.features.cardTerminal.data.repository.CardTerminalRepositoryImpl
import org.example.project.features.cardTerminal.domain.models.CardTerminalRecord
import org.example.project.features.cardTerminal.domain.repository.CardTerminalRepository
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Behaviour [CardTerminalRepositoryImpl] must show on every engine; each call runs in the engine's write transaction.
 * The clock is injected, so `created_at`/`updated_at` are the test's.
 */
abstract class CardTerminalRepositoryContract {
    abstract fun newEngine(): DatabaseEngine

    /** Cleanup that must run once the engine is closed (deleting a database file). */
    protected open fun afterEngineClosed() = Unit

    private lateinit var engine: DatabaseEngine
    private lateinit var repository: CardTerminalRepository
    private var clock = at(9)
    private var shopId = 0L

    @BeforeEach
    fun setUpContract() {
        engine = newEngine()
        repository = CardTerminalRepositoryImpl(engine) { clock }
        shopId = write { EcrTestSeeds.shop(engine.driver) }
    }

    @AfterEach
    fun closeEngine() {
        engine.close()
        afterEngineClosed()
    }

    private fun <T> write(block: () -> T): T = runBlocking { engine.transactor.run(write = true, block = block) }

    private fun at(hour: Int) = LocalDateTime(2026, 11, 7, hour, 0, 0)

    private fun create(name: String = "Counter"): CardTerminalRecord =
        write { repository.create(name = name, host = "10.0.0.7", port = 20007, password = "123456", shopInfoId = shopId) }

    private fun get(id: Long): CardTerminalRecord = checkNotNull(write { repository.getById(id) })

    @Test
    fun `create stores every field, active, disconnected and idle`() {
        val created = create("Counter")

        assertEquals(
            CardTerminalRecord(
                id = created.id,
                name = "Counter",
                host = "10.0.0.7",
                port = 20007,
                password = "123456",
                terminalId = null,
                softwareVersion = null,
                isActive = true,
                isConnected = false,
                isBusy = false,
                shopInfoId = shopId,
                createdAt = at(9),
                updatedAt = at(9),
            ),
            created,
        )
        assertEquals(created, get(created.id))
    }

    @Test
    fun `update changes only the given fields and stamps updated_at`() {
        val created = create("Counter")
        clock = at(10)

        val updated = write { repository.update(created.id, name = null, host = "10.0.0.8", port = null, password = null) }

        assertEquals(created.copy(host = "10.0.0.8", updatedAt = at(10)), updated)
        assertNull(write { repository.update(99_999, name = "x", host = null, port = null, password = null) })
    }

    @Test
    fun `deactivate keeps the row and stamps updated_at`() {
        val created = create()
        clock = at(11)

        assertTrue(write { repository.deactivate(created.id) })

        assertEquals(created.copy(isActive = false, updatedAt = at(11)), get(created.id))
        assertFalse(write { repository.deactivate(99_999) })
    }

    @Test
    fun `claimBusy wins only while idle, releaseBusy frees it, an unknown id is false`() {
        val created = create()

        assertTrue(write { repository.claimBusy(created.id) })
        assertFalse(write { repository.claimBusy(created.id) })
        assertTrue(get(created.id).isBusy)
        assertTrue(write { repository.releaseBusy(created.id) })
        assertFalse(get(created.id).isBusy)
        assertTrue(write { repository.claimBusy(created.id) })
        assertFalse(write { repository.claimBusy(99_999) })
        assertFalse(write { repository.releaseBusy(99_999) })
    }

    @Test
    fun `updateConnectionState and updateTerminalInfo stamp updated_at, keep null info fields, and are false for an unknown id`() {
        val created = create()
        clock = at(12)

        assertTrue(write { repository.updateConnectionState(created.id, true) })
        assertTrue(write { repository.updateTerminalInfo(created.id, "29001234", "v1.2") })
        assertTrue(write { repository.updateTerminalInfo(created.id, null, null) })

        assertEquals(
            created.copy(isConnected = true, terminalId = "29001234", softwareVersion = "v1.2", updatedAt = at(12)),
            get(created.id),
        )
        assertFalse(write { repository.updateConnectionState(99_999, true) })
        assertFalse(write { repository.updateTerminalInfo(99_999, "x", null) })
    }

    @Test
    fun `resetRuntimeState clears connected and busy on every row and leaves updated_at`() {
        val first = create("A")
        val second = create("B")
        write {
            repository.updateConnectionState(first.id, true)
            repository.claimBusy(first.id)
            repository.updateConnectionState(second.id, true)
        }
        val firstBefore = get(first.id)
        val secondBefore = get(second.id)
        clock = at(13)

        assertEquals(2, write { repository.resetRuntimeState() })

        assertEquals(firstBefore.copy(isConnected = false, isBusy = false), get(first.id))
        assertEquals(secondBefore.copy(isConnected = false, isBusy = false), get(second.id))
    }

    @Test
    fun `lists are ordered by id and getActiveTerminals hides deactivated rows`() {
        val ids = listOf(create("C"), create("A"), create("B")).map { it.id }
        write { repository.deactivate(ids[1]) }

        assertEquals(ids, write { repository.getAll() }.map { it.id })
        assertEquals(listOf(ids[0], ids[2]), write { repository.getActiveTerminals() }.map { it.id })
    }

    @Test
    fun `an unknown shop is a foreign-key violation`() {
        val failure =
            assertFailsWith<Throwable> {
                write { repository.create(name = "x", host = "h", port = 1, password = "0", shopInfoId = 99_999) }
            }
        assertEquals(DbErrorKind.FOREIGN_KEY_VIOLATION, engine.errors.kindOf(failure))
    }
}
