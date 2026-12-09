package org.example.project.features.issuereport

import app.cash.sqldelight.db.QueryResult
import app.cash.sqldelight.db.SqlCursor
import kotlinx.coroutines.runBlocking
import org.example.project.db.DatabaseEngine
import org.example.project.features.issuereport.data.repository.IssueReportSettingsRepositoryImpl
import org.example.project.features.issuereport.domain.models.IssueReportTargetEdit
import org.example.project.features.issuereport.domain.repository.IssueReportSettingsRepository
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import java.time.Instant
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull

/**
 * Behaviour [IssueReportSettingsRepositoryImpl] must show on every engine. Subclasses supply a fresh, empty
 * database with the accounting schema per test through [newEngine]. Every call runs inside the engine's own
 * write transaction, as the settings service runs it.
 */
abstract class IssueReportSettingsRepositoryContract {
    abstract fun newEngine(): DatabaseEngine

    /** Cleanup that must run once the engine is closed (deleting a database file). */
    protected open fun afterEngineClosed() = Unit

    protected lateinit var engine: DatabaseEngine
    private lateinit var repository: IssueReportSettingsRepository
    private var now: Instant = Instant.parse("2026-11-08T08:00:00Z")

    @BeforeEach
    fun setUpContract() {
        engine = newEngine()
        repository = IssueReportSettingsRepositoryImpl(engine) { now }
    }

    @AfterEach
    fun closeEngine() {
        engine.close()
        afterEngineClosed()
    }

    private fun <T> write(block: () -> T): T = runBlocking { engine.transactor.run(write = true, block = block) }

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

    private fun createRow() = write { repository.insertDefaultsIfAbsent() }

    @Test
    fun `loadOrNull is null on an empty table`() {
        assertNull(write { repository.loadOrNull() })
    }

    @Test
    fun `inserting the defaults twice leaves one row with the defaults`() {
        createRow()
        createRow()

        val row = write { repository.load() }
        assertEquals(1L, rowCount())
        assertEquals("https://api.github.com", row.apiBaseUrl)
        assertFalse(row.useUpdateToken)
        assertNull(row.owner)
        assertNull(row.repo)
        assertNull(row.isPublic)
        assertNull(row.tokenCiphertext)
        assertNull(row.tokenNonce)
        assertNull(row.tokenSetAt)
    }

    @Test
    fun `saveTarget changes only the target columns and updated_at`() {
        createRow()
        write { repository.storeToken(ciphertext = "c1", nonce = "n1") }
        val tokenSetAt = now
        now = Instant.parse("2026-11-09T10:30:00Z")

        write { repository.saveTarget(IssueReportTargetEdit("acme", "pos", "https://github.example.com/api/v3", isPublic = true, useUpdateToken = true)) }

        val row = write { repository.load() }
        assertEquals("acme", row.owner)
        assertEquals("pos", row.repo)
        assertEquals("https://github.example.com/api/v3", row.apiBaseUrl)
        assertEquals(true, row.isPublic)
        assertEquals(true, row.useUpdateToken)
        assertEquals(now, row.updatedAt)
        assertEquals("c1", row.tokenCiphertext, "a stored ciphertext survives a target save")
        assertEquals("n1", row.tokenNonce)
        assertEquals(tokenSetAt, row.tokenSetAt)
    }

    @Test
    fun `storeToken sets all three token columns with the clock value`() {
        createRow()
        now = Instant.parse("2026-11-10T12:00:00Z")

        write { repository.storeToken(ciphertext = "cipher", nonce = "nonce") }

        val row = write { repository.load() }
        assertEquals("cipher", row.tokenCiphertext)
        assertEquals("nonce", row.tokenNonce)
        assertEquals(now, row.tokenSetAt)
        assertEquals(now, row.updatedAt)
    }

    @Test
    fun `clearToken nulls all three token columns`() {
        createRow()
        write { repository.storeToken(ciphertext = "cipher", nonce = "nonce") }
        now = Instant.parse("2026-11-11T12:00:00Z")

        write { repository.clearToken() }

        val row = write { repository.load() }
        assertNull(row.tokenCiphertext)
        assertNull(row.tokenNonce)
        assertNull(row.tokenSetAt)
        assertEquals(now, row.updatedAt)
    }
}
