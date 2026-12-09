package org.example.project.features.update

import kotlinx.coroutines.runBlocking
import org.example.project.db.DatabaseEngine
import org.example.project.db.sqlite.SqliteDrivers
import org.example.project.db.sqlite.SqliteEngine
import org.example.project.db.testing.SqliteTestFile
import org.example.project.features.update.data.crypto.TokenCipher
import org.example.project.features.update.data.repository.UpdateSettingsRepositoryImpl
import org.example.project.features.update.data.service.UpdateSettingsServiceImpl
import org.example.project.features.update.domain.models.UpdateChannel
import org.example.project.features.update.domain.models.UpdateCheckOutcome
import org.example.project.features.update.domain.models.UpdateSettingsEdit
import org.example.project.features.update.domain.repository.UpdateSettingsRepository
import org.example.project.features.update.domain.service.UpdateSettingsService
import org.example.project.platform.db.PlatformDatabase
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test
import java.time.Instant
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * The three token states the service must keep apart -- no token, a token this host can open, and a
 * token this host cannot open -- plus the plain settings round trip, on a real SQLite database. Collapsing
 * the last two token states (reporting a backup-restored token as simply "unset") is the defect these
 * tests exist to prevent.
 */
@DisplayName("UpdateSettingsService")
class UpdateSettingsServiceImplTest {
    private val key = TokenCipher.generateKeyBase64()
    private val now: Instant = Instant.parse("2026-11-04T08:00:00Z")
    private lateinit var file: SqliteTestFile
    private lateinit var engine: DatabaseEngine
    private lateinit var repository: UpdateSettingsRepository
    private lateinit var service: UpdateSettingsService

    @BeforeEach
    fun setUp() {
        file = SqliteTestFile()
        engine = SqliteEngine(SqliteDrivers.openFile(file.path))
        PlatformDatabase.Schema.create(engine.driver)
        repository = UpdateSettingsRepositoryImpl(engine) { now }
        service = serviceWith(TokenCipher(key))
    }

    @AfterEach
    fun tearDown() {
        engine.close()
        file.close()
    }

    private fun serviceWith(cipher: TokenCipher): UpdateSettingsService = UpdateSettingsServiceImpl(repository, cipher, engine.transactor, engine.writeLock)

    private fun storedCiphertext(): String? =
        runBlocking {
            engine.transactor.run(write = true) {
                repository.insertDefaultsIfAbsent()
                repository.load().tokenCiphertext
            }
        }

    @Test
    fun `defaults to the public channel with auto-apply off`() =
        runBlocking {
            val s = service.load()
            assertEquals(UpdateChannel.PUBLIC, s.channel)
            assertEquals("zenbon-pos", s.channel.repoName, "the public channel names the open repository")
            assertEquals("https://api.github.com", s.apiBaseUrl)
            assertFalse(s.autoApply)
            assertNull(s.token)
            assertFalse(s.tokenUndecryptable)
            assertNull(s.tokenSetAt)
        }

    @Test
    fun `stores a token encrypted and reads it back decrypted`() =
        runBlocking {
            service.setToken("ghp_x")
            val s = service.load()
            assertEquals("ghp_x", s.token)
            assertFalse(s.tokenUndecryptable)
            assertEquals(now, s.tokenSetAt)
        }

    @Test
    fun `the stored column holds ciphertext, never the plaintext token`() =
        runBlocking {
            service.setToken("ghp_x")
            val stored = assertNotNull(storedCiphertext())
            assertNotEquals("ghp_x", stored)
            assertFalse(stored.contains("ghp_x"))
        }

    @Test
    fun `a token sealed under another key reads back as undecryptable`() =
        runBlocking {
            service.setToken("ghp_x")
            val s = serviceWith(TokenCipher(TokenCipher.generateKeyBase64())).load()
            assertNull(s.token)
            assertTrue(s.tokenUndecryptable, "a foreign-key token must be reported, not silently absent")
        }

    @Test
    fun `a host with no key at all reports undecryptable rather than unset`() =
        runBlocking {
            service.setToken("ghp_x")
            val s = serviceWith(TokenCipher(null)).load()
            assertNull(s.token)
            assertTrue(s.tokenUndecryptable)
        }

    @Test
    fun `clearing the token clears both columns`() =
        runBlocking {
            service.setToken("ghp_x")
            service.clearToken()
            val s = service.load()
            assertNull(s.token)
            assertFalse(s.tokenUndecryptable)
            assertNull(s.tokenSetAt)
            assertNull(storedCiphertext())
        }

    @Test
    fun `a blank token is refused and nothing is stored`() =
        runBlocking {
            assertFailsWith<IllegalArgumentException> { service.setToken("  ") }
            assertNull(storedCiphertext())
        }

    @Test
    fun `a host with no key refuses to store a token`() =
        runBlocking {
            assertFailsWith<IllegalStateException> { serviceWith(TokenCipher(null)).setToken("ghp_x") }
            assertNull(storedCiphertext())
        }

    @Test
    fun `save returns the stored settings and keeps the token`() =
        runBlocking {
            service.setToken("ghp_x")
            val saved = service.save(UpdateSettingsEdit(UpdateChannel.PRIVATE, "https://github.example.com/api/v3", autoApply = true))
            assertEquals(UpdateChannel.PRIVATE, saved.channel)
            assertEquals("https://github.example.com/api/v3", saved.apiBaseUrl)
            assertTrue(saved.autoApply)
            assertEquals("ghp_x", saved.token)
            assertEquals(saved, service.load())
        }

    @Test
    fun `a recorded check and the staged path show in load`() =
        runBlocking {
            val checkedAt = Instant.parse("2026-11-05T09:15:00Z")
            service.recordCheck(UpdateCheckOutcome(checkedAt, "UPDATE_AVAILABLE", "1.3.0", "notes", 42L, "OPEN_BILLS"))
            service.setStagedPath("/tmp/staged.zip")

            val s = service.load()
            assertEquals(checkedAt, s.lastCheckedAt)
            assertEquals("UPDATE_AVAILABLE", s.lastCheckOutcome)
            assertEquals("1.3.0", s.availableVersion)
            assertEquals("notes", s.availableNotes)
            assertEquals(42L, s.availableAssetId)
            assertEquals("OPEN_BILLS", s.lastBlockedReason)
            assertEquals("/tmp/staged.zip", s.stagedPath)
        }

    @Test
    fun `writes on a fresh install create the row first`() =
        runBlocking {
            // No load() before: every write must ensure the row itself, as the old repository did.
            service.setStagedPath("/tmp/staged.zip")
            assertEquals("/tmp/staged.zip", service.load().stagedPath)
        }
}
