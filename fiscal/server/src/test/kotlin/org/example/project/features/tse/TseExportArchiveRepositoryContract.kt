package org.example.project.features.tse

import kotlinx.coroutines.runBlocking
import kotlinx.datetime.LocalDateTime
import org.example.project.core.domain.enums.tse.TseExportArchiveOrigin
import org.example.project.db.DatabaseEngine
import org.example.project.features.tse.data.repository.TseExportArchiveRepositoryImpl
import org.example.project.features.tse.domain.models.TseExportArchiveRecord
import org.example.project.features.tse.domain.repository.TseExportArchiveRepository
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import java.sql.SQLException
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Behaviour [TseExportArchiveRepositoryImpl] must show on every engine. Subclasses supply a fresh, empty
 * database with the fiscal schema per test through [newEngine]. Every call runs inside the engine's own
 * write transaction, as the services run it.
 */
abstract class TseExportArchiveRepositoryContract {
    abstract fun newEngine(): DatabaseEngine

    /** Cleanup that must run once the engine is closed (deleting a database file). */
    protected open fun afterEngineClosed() = Unit

    protected lateinit var engine: DatabaseEngine
    private lateinit var repository: TseExportArchiveRepository

    @BeforeEach
    fun setUpContract() {
        engine = newEngine()
        repository = TseExportArchiveRepositoryImpl(engine)
    }

    @AfterEach
    fun closeEngine() {
        engine.close()
        afterEngineClosed()
    }

    private fun <T> write(block: () -> T): T = runBlocking { engine.transactor.run(write = true, block = block) }

    private fun record(
        sha256: String,
        serialHex: String = SERIAL,
        tanrFrom: Long? = 0,
        fileName: String = "tse_export_$sha256.tar",
    ) = TseExportArchiveRecord(
        fileName = fileName,
        filePath = "/var/lib/pos/tse/$fileName",
        tseSerialHex = serialHex,
        tanrFrom = tanrFrom,
        tanrTo = tanrFrom?.plus(100),
        signatureCounterFrom = 1641,
        signatureCounterTo = 2398,
        logTimeFrom = 1_778_000_000,
        logTimeTo = 1_778_081_041,
        sizeBytes = 4096,
        sha256 = sha256,
        origin = TseExportArchiveOrigin.EXPORT_AND_DELETE,
        createdAt = LocalDateTime.parse("2026-05-06T17:24:01"),
        createdByEmployeeId = "emp-1",
    )

    private fun insert(record: TseExportArchiveRecord) = write { repository.insert(record) }

    @Test
    fun `insert then findBySha256 matches case-insensitively`() {
        val stored = insert(record(sha256 = "AB".repeat(32)))

        assertEquals(stored, write { repository.findBySha256("ab".repeat(32)) })
        assertEquals(stored, write { repository.findBySha256("Ab".repeat(32)) })
        assertNull(write { repository.findBySha256("cd".repeat(32)) })
    }

    @Test
    fun `findBySerial orders by tanr_from with nulls last, then id`() {
        val noRange = insert(record(sha256 = "01".repeat(32), tanrFrom = null))
        val high = insert(record(sha256 = "02".repeat(32), tanrFrom = 500))
        val lowFirst = insert(record(sha256 = "03".repeat(32), tanrFrom = 10))
        val noRangeSecond = insert(record(sha256 = "04".repeat(32), tanrFrom = null))
        val lowSecond = insert(record(sha256 = "05".repeat(32), tanrFrom = 10))
        insert(record(sha256 = "06".repeat(32), serialHex = "CD".repeat(32), tanrFrom = 1))

        val ids = write { repository.findBySerial(SERIAL.lowercase()) }.map { it.id }

        assertEquals(listOf(lowFirst.id, lowSecond.id, high.id, noRange.id, noRangeSecond.id), ids)
    }

    @Test
    fun `insert stores serial upper-case and sha lower-case and returns the stored row`() {
        val inserted = insert(record(sha256 = "EF".repeat(32), serialHex = SERIAL.lowercase()))

        assertTrue(inserted.id > 0)
        assertEquals(SERIAL, inserted.tseSerialHex)
        assertEquals("ef".repeat(32), inserted.sha256)
        val found = assertNotNull(write { repository.findBySerial(SERIAL) }.singleOrNull())
        assertEquals(found, inserted)
        val expected = record(sha256 = "EF".repeat(32), serialHex = SERIAL.lowercase())
        assertEquals(expected.copy(id = inserted.id, tseSerialHex = SERIAL, sha256 = "ef".repeat(32)), found)
    }

    @Test
    fun `a duplicate sha256 is refused`() {
        insert(record(sha256 = "AA".repeat(32), fileName = "first.tar"))

        assertFailsWith<SQLException> { insert(record(sha256 = "aa".repeat(32), fileName = "second.tar")) }
        assertEquals(listOf("first.tar"), write { repository.findBySerial(SERIAL) }.map { it.fileName })
    }

    private companion object {
        val SERIAL = "AB".repeat(32)
    }
}
