package org.example.project.features.update

import app.cash.sqldelight.db.QueryResult
import app.cash.sqldelight.db.SqlCursor
import kotlinx.coroutines.runBlocking
import org.example.project.db.DatabaseEngine
import org.example.project.features.update.data.repository.UpdateSettingsRepositoryImpl
import org.example.project.features.update.domain.models.UpdateChannel
import org.example.project.features.update.domain.models.UpdateCheckOutcome
import org.example.project.features.update.domain.models.UpdateSettingsEdit
import org.example.project.features.update.domain.repository.UpdateSettingsRepository
import org.example.project.features.update.domain.repository.UpdateSettingsRow
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import java.time.Duration
import java.time.Instant
import java.time.OffsetDateTime
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Behaviour [UpdateSettingsRepositoryImpl] must show on every engine. Subclasses supply a fresh, empty
 * database with the platform schema per test through [newEngine]. Every call runs inside the engine's own
 * write transaction, as the service runs it.
 */
abstract class UpdateSettingsRepositoryContract {
    abstract fun newEngine(): DatabaseEngine

    /** Cleanup that must run once the engine is closed (deleting a database file). */
    protected open fun afterEngineClosed() = Unit

    protected lateinit var engine: DatabaseEngine
    protected lateinit var repository: UpdateSettingsRepository

    /** The repository's clock: fixed, so `updated_at` and `token_set_at` are predictable. */
    protected val now: Instant = Instant.parse("2026-11-04T08:00:00Z")

    @BeforeEach
    fun setUpContract() {
        engine = newEngine()
        repository = UpdateSettingsRepositoryImpl(engine) { now }
    }

    @AfterEach
    fun closeEngine() {
        engine.close()
        afterEngineClosed()
    }

    protected fun <T> write(block: () -> T): T = runBlocking { engine.transactor.run(write = true, block = block) }

    private fun loaded(): UpdateSettingsRow =
        write {
            repository.insertDefaultsIfAbsent()
            repository.load()
        }

    protected fun rowCount(): Long =
        write {
            val count = { cursor: SqlCursor ->
                cursor.next()
                QueryResult.Value(cursor.getLong(0)!!)
            }
            engine.driver.executeQuery(null, "SELECT COUNT(*) FROM update_settings", count, 0).value
        }

    @Test
    fun `an empty table has no row until the defaults are inserted`() {
        assertNull(write { repository.loadOrNull() })
        write { repository.insertDefaultsIfAbsent() }
        assertEquals(UpdateChannel.PUBLIC.name, write { repository.loadOrNull() }?.channel)
    }

    @Test
    fun `an empty table yields the defaults once the row is inserted`() {
        val row = loaded()

        assertEquals(UpdateChannel.PUBLIC.name, row.channel)
        assertEquals("https://api.github.com", row.apiBaseUrl)
        assertFalse(row.autoApply)
        assertNull(row.tokenCiphertext)
        assertNull(row.tokenNonce)
        assertNull(row.tokenSetAt)
        assertNull(row.lastCheckedAt)
        assertNull(row.lastCheckOutcome)
        assertNull(row.lastBlockedReason)
        assertNull(row.availableVersion)
        assertNull(row.availableNotes)
        assertNull(row.availableAssetId)
        assertNull(row.stagedPath)
    }

    @Test
    fun `updated_at of a row created purely from defaults reads back`() {
        // No write has set it: the value is the column default (now() on Postgres, strftime(...) || '000Z' on SQLite).
        val updatedAt = loaded().updatedAt
        val drift = Duration.between(updatedAt, Instant.now()).abs()
        assertTrue(drift < Duration.ofMinutes(5), "updated_at default $updatedAt is not the current time")
    }

    @Test
    fun `insertDefaultsIfAbsent twice leaves one row`() {
        write { repository.insertDefaultsIfAbsent() }
        write { repository.insertDefaultsIfAbsent() }
        write {
            repository.insertDefaultsIfAbsent()
            repository.insertDefaultsIfAbsent()
        }

        assertEquals(1L, rowCount())
    }

    @Test
    fun `a check recorded at a non-UTC offset reads back as the same instant`() {
        val checkedAt = OffsetDateTime.parse("2026-11-05T10:15:00+01:00").toInstant()
        write {
            repository.insertDefaultsIfAbsent()
            repository.recordCheck(
                UpdateCheckOutcome(
                    checkedAt = checkedAt,
                    outcome = "UPDATE_AVAILABLE",
                    availableVersion = "1.3.0",
                    availableNotes = "notes",
                    availableAssetId = 4_200_000_000L,
                    blockedReason = "OPEN_BILLS",
                ),
            )
        }

        val row = loaded()
        assertEquals(checkedAt, row.lastCheckedAt)
        assertEquals(Instant.parse("2026-11-05T09:15:00Z"), row.lastCheckedAt)
        assertEquals("UPDATE_AVAILABLE", row.lastCheckOutcome)
        assertEquals("1.3.0", row.availableVersion)
        assertEquals("notes", row.availableNotes)
        assertEquals(4_200_000_000L, row.availableAssetId)
        assertEquals("OPEN_BILLS", row.lastBlockedReason)
        assertEquals(now, row.updatedAt)
    }

    @Test
    fun `a later check clears the release fields and the blocker`() {
        val first = OffsetDateTime.parse("2026-11-05T10:15:00+01:00").toInstant()
        write {
            repository.insertDefaultsIfAbsent()
            repository.recordCheck(UpdateCheckOutcome(first, "UPDATE_AVAILABLE", "1.3.0", "n", 1L, "OPEN_BILLS"))
            repository.recordCheck(UpdateCheckOutcome(first.plusSeconds(60), "UP_TO_DATE"))
        }

        val row = loaded()
        assertEquals(first.plusSeconds(60), row.lastCheckedAt)
        assertEquals("UP_TO_DATE", row.lastCheckOutcome)
        assertNull(row.availableVersion)
        assertNull(row.availableNotes)
        assertNull(row.availableAssetId)
        assertNull(row.lastBlockedReason)
    }

    @Test
    fun `saved settings round-trip and leave the token untouched`() {
        write {
            repository.insertDefaultsIfAbsent()
            repository.storeToken(ciphertext = "c1", nonce = "n1")
            repository.saveEdit(UpdateSettingsEdit(UpdateChannel.PRIVATE, "https://github.example.com/api/v3", autoApply = true))
        }

        val row = loaded()
        assertEquals("PRIVATE", row.channel)
        assertEquals("https://github.example.com/api/v3", row.apiBaseUrl)
        assertTrue(row.autoApply)
        assertEquals("c1", row.tokenCiphertext)
        assertEquals("n1", row.tokenNonce)
        assertEquals(now, row.updatedAt)
    }

    @Test
    fun `a stored token keeps ciphertext and nonce together and clearing removes both`() {
        write {
            repository.insertDefaultsIfAbsent()
            repository.storeToken(ciphertext = "cipher", nonce = "nonce")
        }
        loaded().let { row ->
            assertEquals("cipher", row.tokenCiphertext)
            assertEquals("nonce", row.tokenNonce)
            assertEquals(now, row.tokenSetAt)
        }

        write {
            repository.insertDefaultsIfAbsent()
            repository.clearToken()
        }
        loaded().let { row ->
            assertNull(row.tokenCiphertext)
            assertNull(row.tokenNonce)
            assertNull(row.tokenSetAt)
        }
    }

    @Test
    fun `the staged path is set and cleared`() {
        write {
            repository.insertDefaultsIfAbsent()
            repository.setStagedPath("/opt/zenbon/staging/pos-server.jar")
        }
        assertEquals("/opt/zenbon/staging/pos-server.jar", loaded().stagedPath)

        write {
            repository.insertDefaultsIfAbsent()
            repository.setStagedPath(null)
        }
        assertNull(loaded().stagedPath)
    }
}
