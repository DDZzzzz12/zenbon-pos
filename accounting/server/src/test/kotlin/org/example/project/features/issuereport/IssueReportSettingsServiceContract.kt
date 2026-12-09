package org.example.project.features.issuereport

import app.cash.sqldelight.db.QueryResult
import app.cash.sqldelight.db.SqlCursor
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.runBlocking
import org.example.project.core.locks.AccountingLocks
import org.example.project.db.DatabaseEngine
import org.example.project.features.issuereport.data.repository.IssueReportSettingsRepositoryImpl
import org.example.project.features.issuereport.data.service.IssueReportSettingsServiceImpl
import org.example.project.features.issuereport.domain.repository.IssueReportSettingsRepository
import org.example.project.features.issuereport.domain.service.IssueReportSettingsService
import org.example.project.features.update.data.crypto.TokenCipher
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import java.time.Instant
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Behaviour [IssueReportSettingsServiceImpl] must show on every engine: the token states it keeps apart (no
 * token, a token this host can open, a token it cannot), the target round trip, and the lock-guarded
 * creation of the singleton row. Subclasses supply a fresh, empty database with the accounting schema per
 * test through [newEngine].
 */
abstract class IssueReportSettingsServiceContract {
    abstract fun newEngine(): DatabaseEngine

    /** Cleanup that must run once the engine is closed (deleting a database file). */
    protected open fun afterEngineClosed() = Unit

    protected lateinit var engine: DatabaseEngine
    private lateinit var repository: IssueReportSettingsRepository
    private lateinit var writeLock: RecordingWriteLock
    private lateinit var service: IssueReportSettingsService
    private val key = TokenCipher.generateKeyBase64()
    private val now: Instant = Instant.parse("2026-11-08T08:00:00Z")

    @BeforeEach
    fun setUpContract() {
        engine = newEngine()
        repository = IssueReportSettingsRepositoryImpl(engine) { now }
        writeLock = RecordingWriteLock(engine.writeLock)
        service = serviceWith(TokenCipher(key))
    }

    @AfterEach
    fun closeEngine() {
        engine.close()
        afterEngineClosed()
    }

    private fun serviceWith(cipher: TokenCipher): IssueReportSettingsService = IssueReportSettingsServiceImpl(repository, cipher, engine.transactor, writeLock)

    private fun storedCiphertext(): String? = runBlocking { engine.transactor.run { repository.loadOrNull()?.tokenCiphertext } }

    private fun rowCount(): Long =
        runBlocking {
            engine.transactor.run {
                val mapper = { cursor: SqlCursor ->
                    cursor.next()
                    QueryResult.Value(requireNotNull(cursor.getLong(0)))
                }
                engine.driver.executeQuery(null, "SELECT COUNT(*) FROM issue_report_settings", mapper, 0).value
            }
        }

    @Test
    fun `a fresh row has no overrides and no token`() =
        runBlocking {
            val s = service.load()
            assertNull(s.owner)
            assertNull(s.repo)
            assertNull(s.isPublic)
            assertNull(s.token)
            assertFalse(s.tokenUndecryptable)
            assertNull(s.tokenSetAt)
            assertEquals("https://api.github.com", s.apiBaseUrl)
            assertFalse(s.useUpdateToken, "reusing the update token is an explicit opt-in, off by default")
        }

    @Test
    fun `the update-token choice round-trips and leaves the own token alone`() =
        runBlocking {
            service.setToken("github_pat_secret")
            val on = service.saveTarget("acme", "pos", "https://api.github.com", isPublic = false, useUpdateToken = true)
            assertTrue(on.useUpdateToken)
            assertEquals("github_pat_secret", on.token)
            assertEquals(on, service.load())

            val off = service.saveTarget("acme", "pos", "https://api.github.com", isPublic = false, useUpdateToken = false)
            assertFalse(off.useUpdateToken)
            assertEquals("github_pat_secret", off.token)
        }

    @Test
    fun `saving a target keeps the token`() =
        runBlocking {
            service.setToken("github_pat_secret")
            service.saveTarget("acme", "pos", "https://api.github.com", isPublic = true, useUpdateToken = false)
            val s = service.load()
            assertEquals("acme", s.owner)
            assertEquals("pos", s.repo)
            assertEquals(true, s.isPublic)
            assertEquals("github_pat_secret", s.token)
            assertEquals(now, s.tokenSetAt)
        }

    @Test
    fun `the stored ciphertext never contains the plaintext`() =
        runBlocking {
            service.setToken("github_pat_secret")
            val stored = assertNotNull(storedCiphertext())
            assertFalse(stored.contains("github_pat"), stored)
        }

    @Test
    fun `a token sealed by another host's key reads as undecryptable, not unset`() =
        runBlocking {
            service.setToken("github_pat_secret")
            val s = serviceWith(TokenCipher(TokenCipher.generateKeyBase64())).load()
            assertNull(s.token)
            assertTrue(s.tokenUndecryptable, "a foreign-key token must be reported, not silently absent")
        }

    @Test
    fun `clearing removes the token completely`() =
        runBlocking {
            service.setToken("github_pat_secret")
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
    fun `the row lock is taken only while the row is missing`() =
        runBlocking {
            service.load()
            assertEquals(listOf(AccountingLocks.ISSUE_REPORT_SETTINGS_ROW), writeLock.keys)

            service.load()
            service.saveTarget("acme", "pos", "https://api.github.com", isPublic = false, useUpdateToken = false)
            assertEquals(listOf(AccountingLocks.ISSUE_REPORT_SETTINGS_ROW), writeLock.keys, "an existing row takes no lock")
        }

    @Test
    fun `two concurrent first loads create one row`() =
        runBlocking {
            coroutineScope { List(2) { async(Dispatchers.IO) { service.load() } }.awaitAll() }
            assertEquals(1L, rowCount())
        }

    @Test
    fun `setToken without a key fails before writing`() =
        runBlocking {
            service.load()
            val before = engine.transactor.run { repository.load() }

            assertFailsWith<IllegalStateException> { serviceWith(TokenCipher(null)).setToken("github_pat_secret") }

            assertEquals(before, engine.transactor.run { repository.load() })
        }
}
