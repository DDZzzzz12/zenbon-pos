package org.example.project.features.terminal

import kotlinx.coroutines.runBlocking
import kotlinx.datetime.LocalDateTime
import org.example.project.db.DatabaseEngine
import org.example.project.db.DbErrorKind
import org.example.project.features.terminal.data.repository.TerminalPairingCodeRepositoryImpl
import org.example.project.features.terminal.domain.repository.TerminalPairingCodeRepository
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
 * Behaviour [TerminalPairingCodeRepositoryImpl] must show on every engine. Subclasses supply a fresh,
 * empty database with the platform schema per test through [newEngine]. Terminals are seeded by raw SQL.
 */
abstract class TerminalPairingCodeRepositoryContract {
    abstract fun newEngine(): DatabaseEngine

    /** Cleanup that must run once the engine is closed (deleting a database file). */
    protected open fun afterEngineClosed() = Unit

    protected lateinit var engine: DatabaseEngine
    protected lateinit var repository: TerminalPairingCodeRepository

    @BeforeEach
    fun setUpContract() {
        engine = newEngine()
        repository = TerminalPairingCodeRepositoryImpl(engine)
    }

    @AfterEach
    fun closeEngine() {
        engine.close()
        afterEngineClosed()
    }

    protected fun <T> write(block: () -> T): T = runBlocking { engine.transactor.run(write = true, block = block) }

    protected fun seedTerminal(clientId: String): Long =
        write {
            engine.driver.execute(
                null,
                "INSERT INTO terminals (terminal_id, registered_at, last_seen_at) VALUES (?, CURRENT_TIMESTAMP, CURRENT_TIMESTAMP)",
                1,
            ) {
                bindString(0, clientId)
            }
            engine.sql.lastInsertId()
        }

    private val noon = LocalDateTime(2026, 11, 5, 12, 0, 0, 0)
    private val later = LocalDateTime(2026, 11, 5, 12, 30, 0, 0)

    @Test
    fun `create then findUnconsumedByCode returns every field`() {
        val terminal = seedTerminal("TER-001")
        val created = write { repository.create(terminal, "123456", noon, 7L, true) }

        val found = write { repository.findUnconsumedByCode("123456") }

        assertNotNull(found)
        assertEquals(created, found)
        assertEquals(terminal, found.terminalId)
        assertEquals("123456", found.code)
        assertEquals(noon, found.expiresAt)
        assertNull(found.consumedAt)
        assertEquals(7L, found.adminSessionEpoch)
        assertTrue(found.registerTseClient)
    }

    @Test
    fun `registerTseClient defaults to false and epoch may be null`() {
        val terminal = seedTerminal("TER-001")
        val created = write { repository.create(terminal, "123456", noon, null) }

        assertFalse(created.registerTseClient)
        assertNull(created.adminSessionEpoch)
    }

    @Test
    fun `the newest of two unconsumed rows with one code wins and a higher id breaks a created_at tie`() {
        val terminal = seedTerminal("TER-001")
        val first = write { repository.create(terminal, "111111", noon, null) }
        val second = write { repository.create(terminal, "111111", later, null) }
        // Whatever created_at the clock gave them, the later insert (newer or equal created_at, higher id) wins.
        assertEquals(second.id, write { repository.findUnconsumedByCode("111111") }?.id)
        assertTrue(second.id > first.id)

        // Force an exact created_at tie: the higher id must still win.
        write {
            engine.driver.execute(null, "UPDATE terminal_pairing_codes SET created_at = '2026-11-05T10:00:00.000000'", 0)
        }
        assertEquals(second.id, write { repository.findUnconsumedByCode("111111") }?.id)

        // An older created_at on the higher id loses to the newer created_at on the lower id.
        write {
            engine.driver.execute(
                null,
                "UPDATE terminal_pairing_codes SET created_at = '2026-11-05T11:00:00.000000' WHERE id = ${first.id}",
                0,
            )
        }
        assertEquals(first.id, write { repository.findUnconsumedByCode("111111") }?.id)
    }

    @Test
    fun `a consumed row is never returned`() {
        val terminal = seedTerminal("TER-001")
        val created = write { repository.create(terminal, "222222", noon, null) }
        write { repository.markConsumed(created.id, noon) }

        assertNull(write { repository.findUnconsumedByCode("222222") })
    }

    @Test
    fun `isCodeLive is true at expiry and false one microsecond later`() {
        val terminal = seedTerminal("TER-001")
        write { repository.create(terminal, "333333", noon, null) }

        assertTrue(write { repository.isCodeLive("333333", noon) })
        assertFalse(write { repository.isCodeLive("333333", LocalDateTime(2026, 11, 5, 12, 0, 0, 1_000)) })
        assertFalse(write { repository.isCodeLive("999999", noon) })
    }

    @Test
    fun `findLiveExpiryByTerminal of an empty list is an empty map`() {
        assertEquals(emptyMap(), write { repository.findLiveExpiryByTerminal(emptyList(), noon) })
    }

    @Test
    fun `findLiveExpiryByTerminal reports only terminals with a live code, at the later expiry`() {
        val withTwoLive = seedTerminal("TER-001")
        val onlyExpired = seedTerminal("TER-002")
        val onlyConsumed = seedTerminal("TER-003")
        val now = LocalDateTime(2026, 11, 5, 12, 10, 0, 0)
        write {
            repository.create(withTwoLive, "100001", LocalDateTime(2026, 11, 5, 12, 20, 0, 0), null)
            repository.create(withTwoLive, "100002", LocalDateTime(2026, 11, 5, 12, 40, 0, 0), null)
            repository.create(onlyExpired, "100003", LocalDateTime(2026, 11, 5, 12, 5, 0, 0), null)
            val consumed = repository.create(onlyConsumed, "100004", LocalDateTime(2026, 11, 5, 12, 50, 0, 0), null)
            repository.markConsumed(consumed.id, now)
        }

        val result = write { repository.findLiveExpiryByTerminal(listOf(withTwoLive, onlyExpired, onlyConsumed), now) }

        assertEquals(mapOf(withTwoLive to LocalDateTime(2026, 11, 5, 12, 40, 0, 0)), result)
    }

    @Test
    fun `markConsumed is true once, false after, and keeps the first value`() {
        val terminal = seedTerminal("TER-001")
        val created = write { repository.create(terminal, "444444", later, null) }

        assertTrue(write { repository.markConsumed(created.id, noon) })
        assertFalse(write { repository.markConsumed(created.id, later) })
        assertFalse(write { repository.markConsumed(created.id + 1000, later) })

        val consumedAt =
            write {
                engine.driver
                    .executeQuery(
                        null,
                        "SELECT consumed_at FROM terminal_pairing_codes WHERE id = ${created.id}",
                        { cursor ->
                            cursor.next()
                            app.cash.sqldelight.db.QueryResult
                                .Value(cursor.getString(0))
                        },
                        0,
                    ).value
            }
        assertTrue(consumedAt!!.startsWith("2026-11-05") && consumedAt.contains("12:00:00"), consumedAt)
    }

    @Test
    fun `consumeAllForTerminal counts what it consumed and leaves other terminals alone`() {
        val mine = seedTerminal("TER-001")
        val other = seedTerminal("TER-002")
        write {
            repository.create(mine, "500001", later, null)
            val already = repository.create(mine, "500002", later, null)
            repository.markConsumed(already.id, noon)
            repository.create(mine, "500003", later, null)
            repository.create(other, "500004", later, null)
        }

        assertEquals(2, write { repository.consumeAllForTerminal(mine, noon) })
        assertEquals(0, write { repository.consumeAllForTerminal(mine, noon) })
        assertNull(write { repository.findUnconsumedByCode("500001") })
        assertNotNull(write { repository.findUnconsumedByCode("500004") })
    }

    @Test
    fun `a code for an unknown terminal is a foreign key violation`() {
        val failure = assertFailsWith<Throwable> { write { repository.create(9_999L, "600000", noon, null) } }

        assertEquals(DbErrorKind.FOREIGN_KEY_VIOLATION, engine.errors.kindOf(failure))
    }
}
