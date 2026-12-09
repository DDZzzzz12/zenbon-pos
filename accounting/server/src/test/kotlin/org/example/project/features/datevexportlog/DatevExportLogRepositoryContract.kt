package org.example.project.features.datevexportlog

import kotlinx.coroutines.runBlocking
import kotlinx.datetime.LocalDateTime
import org.example.project.core.domain.enums.setting.DatevExportSource
import org.example.project.db.DatabaseEngine
import org.example.project.features.datevexportlog.data.repository.DatevExportLogRepositoryImpl
import org.example.project.features.datevexportlog.domain.models.DatevExportLog
import org.example.project.features.datevexportlog.domain.models.DatevExportType
import org.example.project.features.datevexportlog.domain.repository.DatevExportLogRepository
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import java.util.UUID
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Behaviour [DatevExportLogRepositoryImpl] must show on every engine. Subclasses supply a fresh, empty
 * database with the accounting schema per test through [newEngine]. Every call runs inside the engine's
 * own write transaction, as the services run it.
 */
abstract class DatevExportLogRepositoryContract {
    abstract fun newEngine(): DatabaseEngine

    /** Cleanup that must run once the engine is closed (deleting a database file). */
    protected open fun afterEngineClosed() = Unit

    protected lateinit var engine: DatabaseEngine
    private lateinit var repository: DatevExportLogRepository
    private var now = LocalDateTime.parse("2026-07-01T08:00:00")

    @BeforeEach
    fun setUpContract() {
        engine = newEngine()
        repository = DatevExportLogRepositoryImpl(engine) { now }
    }

    @AfterEach
    fun closeEngine() {
        engine.close()
        afterEngineClosed()
    }

    private fun <T> write(block: () -> T): T = runBlocking { engine.transactor.run(write = true, block = block) }

    private fun at(text: String) = LocalDateTime.parse(text)

    private fun log(
        type: DatevExportType = DatevExportType.KASSENBUCH,
        start: String = "2026-06-01T00:00:00",
        end: String = "2026-07-01T00:00:00",
        source: DatevExportSource = DatevExportSource.AUTO,
        user: UUID = UUID.randomUUID(),
    ): DatevExportLog =
        write {
            repository.insert(
                exportType = type,
                periodStart = at(start),
                periodEnd = at(end),
                exportedByUserId = user,
                source = source,
                fileHash = "hash",
                fileName = "file.zip",
                rowCount = 87,
                entryCount = 12,
                periodFolder = "2026-06",
            )
        }

    private fun overlapping(
        start: String,
        end: String,
        type: DatevExportType? = null,
        source: DatevExportSource? = DatevExportSource.AUTO,
    ) = write { repository.findOverlapping(at(start), at(end), type, source) }

    @Test
    fun `insert returns the stored row and findById returns every field`() {
        val user = UUID.randomUUID()
        val inserted = log(DatevExportType.AP_LEDGER, source = DatevExportSource.MANUAL, user = user)

        val found = write { repository.findById(inserted.id) }

        assertEquals(inserted, found)
        assertEquals(DatevExportType.AP_LEDGER, inserted.exportType)
        assertEquals(at("2026-06-01T00:00:00"), inserted.periodStart)
        assertEquals(at("2026-07-01T00:00:00"), inserted.periodEnd)
        assertEquals(now, inserted.exportedAt)
        assertEquals(user, inserted.exportedByUserId)
        assertEquals("hash", inserted.fileHash)
        assertEquals("file.zip", inserted.fileName)
        assertEquals(87, inserted.rowCount)
        assertEquals(12, inserted.entryCount)
        assertEquals("2026-06", inserted.periodFolder)
        assertEquals(DatevExportSource.MANUAL, inserted.source)
    }

    @Test
    fun `insert returns the row as stored, at the precision the column keeps`() {
        now = at("2026-07-01T10:15:30.123456789")

        val inserted = log()

        assertEquals(inserted.exportedAt, write { repository.findById(inserted.id) }?.exportedAt)
    }

    @Test
    fun `two inserts get increasing ids`() {
        val first = log()
        val second = log()
        assertTrue(second.id > first.id)
    }

    @Test
    fun `findById of an unknown id is null`() {
        assertNull(write { repository.findById(9_999L) })
    }

    @Test
    fun `adjacent periods do not overlap`() {
        val row = log(start = "2026-06-01T00:00:00", end = "2026-07-01T00:00:00")

        assertEquals(listOf(row.id), overlapping("2026-06-15T00:00:00", "2026-08-01T00:00:00").map { it.id })
        assertTrue(overlapping("2026-07-01T00:00:00", "2026-08-01T00:00:00").isEmpty())
        assertTrue(overlapping("2026-05-01T00:00:00", "2026-06-01T00:00:00").isEmpty())
    }

    @Test
    fun `the type filter narrows the overlap and null means any type`() {
        val kassenbuch = log(DatevExportType.KASSENBUCH)
        val ap = log(DatevExportType.AP_LEDGER)

        assertEquals(listOf(ap.id), overlapping("2026-06-01T00:00:00", "2026-07-01T00:00:00", DatevExportType.AP_LEDGER).map { it.id })
        assertEquals(
            setOf(kassenbuch.id, ap.id),
            overlapping("2026-06-01T00:00:00", "2026-07-01T00:00:00", null).map { it.id }.toSet(),
        )
    }

    @Test
    fun `MANUAL rows are invisible to the default filter and sourceFilter null returns both`() {
        val auto = log(source = DatevExportSource.AUTO)
        val manual = log(source = DatevExportSource.MANUAL)

        assertEquals(listOf(auto.id), overlapping("2026-06-01T00:00:00", "2026-07-01T00:00:00").map { it.id })
        assertEquals(
            setOf(auto.id, manual.id),
            overlapping("2026-06-01T00:00:00", "2026-07-01T00:00:00", source = null).map { it.id }.toSet(),
        )
        assertEquals(
            listOf(manual.id),
            overlapping("2026-06-01T00:00:00", "2026-07-01T00:00:00", source = DatevExportSource.MANUAL).map { it.id },
        )
    }

    @Test
    fun `overlap is ordered by exported_at then id, both descending`() {
        now = at("2026-07-01T08:00:00")
        val oldest = log()
        now = at("2026-07-02T08:00:00")
        val tiedFirst = log()
        val tiedSecond = log()

        val ids = overlapping("2026-06-01T00:00:00", "2026-07-01T00:00:00").map { it.id }

        assertEquals(listOf(tiedSecond.id, tiedFirst.id, oldest.id), ids)
    }

    @Test
    fun `latest end ignores MANUAL rows and other types`() {
        log(end = "2026-07-01T00:00:00")
        log(end = "2026-08-01T00:00:00", source = DatevExportSource.MANUAL)
        log(DatevExportType.AP_LEDGER, end = "2026-09-01T00:00:00")

        val auto = write { repository.findLatestEnd(DatevExportType.KASSENBUCH) }
        val any = write { repository.findLatestEnd(DatevExportType.KASSENBUCH, sourceFilter = null) }

        assertEquals(at("2026-07-01T00:00:00"), auto)
        assertEquals(at("2026-08-01T00:00:00"), any)
    }

    @Test
    fun `latest end of an empty log is null`() {
        assertNull(write { repository.findLatestEnd(DatevExportType.KASSENBUCH) })
    }

    @Test
    fun `period_end of 10 00 sorts after 09 30 15 on the same day`() {
        log(end = "2026-03-01T09:30:15")
        log(end = "2026-03-01T10:00:00")
        log(end = "2026-02-28T23:59:59")

        val latest = write { repository.findLatestEnd(DatevExportType.KASSENBUCH) }

        assertEquals(at("2026-03-01T10:00:00"), latest)
        assertNotEquals(at("2026-03-01T09:30:15"), latest)
    }
}
