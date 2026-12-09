package org.example.project.features.tse

import app.cash.sqldelight.db.QueryResult
import kotlinx.coroutines.runBlocking
import kotlinx.datetime.LocalDateTime
import org.example.project.core.domain.enums.tse.TseEntityType
import org.example.project.core.domain.enums.tse.TseLateSigningReason
import org.example.project.db.DatabaseEngine
import org.example.project.features.tse.data.repository.TseLateSigningRepositoryImpl
import org.example.project.features.tse.domain.repository.TseLateSigningRepository
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Behaviour [TseLateSigningRepositoryImpl] must show on every engine. Subclasses supply a fresh, empty
 * database with the fiscal schema per test through [newEngine]. Every call runs inside the engine's own
 * write transaction, as the services run it. Two `tse_transaction` rows (ids [TX_A], [TX_B]) are seeded
 * with raw SQL for the foreign key.
 */
abstract class TseLateSigningRepositoryContract {
    abstract fun newEngine(): DatabaseEngine

    /** Cleanup that must run once the engine is closed (deleting a database file). */
    protected open fun afterEngineClosed() = Unit

    protected lateinit var engine: DatabaseEngine
    private lateinit var repository: TseLateSigningRepository

    private val queuedAt = LocalDateTime.parse("2026-09-19T00:23:17")
    private val laterAt = LocalDateTime.parse("2026-09-19T02:23:17")
    private val latestAt = LocalDateTime.parse("2026-09-19T04:23:17")

    @BeforeEach
    fun setUpContract() {
        engine = newEngine()
        repository = TseLateSigningRepositoryImpl(engine)
        write {
            listOf(TX_A, TX_B).forEach { id -> engine.driver.execute(null, "INSERT INTO tse_transaction (id) VALUES ($id)", 0) }
        }
    }

    @AfterEach
    fun closeEngine() {
        engine.close()
        afterEngineClosed()
    }

    private fun <T> write(block: () -> T): T = runBlocking { engine.transactor.run(write = true, block = block) }

    private fun queue(
        referenceId: String,
        type: TseEntityType = TseEntityType.BILL,
        at: LocalDateTime = queuedAt,
        reason: TseLateSigningReason = TseLateSigningReason.TSE_UNAVAILABLE,
        text: String = "TSE nicht erreichbar",
    ) = write { repository.recordQueued(type, referenceId, at, reason, text) }

    private fun note(
        referenceId: String,
        type: TseEntityType = TseEntityType.BILL,
    ) = write { repository.noteFor(type, referenceId) }

    /** The stored `tse_transaction_id` of the record of [referenceId] (a BILL); the note does not carry it. */
    private fun storedTransactionId(referenceId: String): Long? =
        write {
            engine.driver
                .executeQuery(
                    identifier = null,
                    sql = "SELECT tse_transaction_id FROM tse_late_signing WHERE entity_type = 'BILL' AND reference_id = '$referenceId'",
                    mapper = { cursor ->
                        check(cursor.next().value) { "no record for $referenceId" }
                        QueryResult.Value(cursor.getLong(0))
                    },
                    parameters = 0,
                ).value
        }

    private fun rowCount(): Long =
        write {
            engine.driver
                .executeQuery(
                    identifier = null,
                    sql = "SELECT COUNT(*) FROM tse_late_signing",
                    mapper = { cursor ->
                        cursor.next()
                        QueryResult.Value(requireNotNull(cursor.getLong(0)))
                    },
                    parameters = 0,
                ).value
        }

    @Test
    fun `recordQueued then noteFor returns pending with the cause`() {
        queue("5179")

        val note = assertNotNull(note("5179"))

        assertTrue(note.pending)
        assertFalse(note.abandoned)
        assertEquals("TSE_UNAVAILABLE", note.reasonCode)
        assertEquals("TSE nicht erreichbar", note.reasonText)
        assertEquals("2026-09-19T00:23:17", note.queuedAt)
        assertNull(note.signedAt)
    }

    @Test
    fun `a second recordQueued keeps the first cause and time`() {
        queue("5179")
        queue("5179", at = laterAt, reason = TseLateSigningReason.PENDING_SWEEP, text = "sweep")

        val note = assertNotNull(note("5179"))

        assertEquals("TSE_UNAVAILABLE", note.reasonCode)
        assertEquals("TSE nicht erreichbar", note.reasonText)
        assertEquals("2026-09-19T00:23:17", note.queuedAt)
        assertEquals(1L, rowCount())
    }

    @Test
    fun `markSigned stamps the time and keeps pending false`() {
        queue("5179")
        write { repository.markSigned(TseEntityType.BILL, "5179", laterAt, tseTransactionId = null) }

        val note = assertNotNull(note("5179"))

        assertFalse(note.pending)
        assertFalse(note.abandoned)
        assertEquals("2026-09-19T02:23:17", note.signedAt)
        assertEquals("2026-09-19T00:23:17", note.queuedAt)
    }

    @Test
    fun `markSigned without a transaction id keeps the existing one`() {
        queue("5179")
        write { repository.markSigned(TseEntityType.BILL, "5179", laterAt, tseTransactionId = TX_A) }
        write { repository.markSigned(TseEntityType.BILL, "5179", latestAt, tseTransactionId = null) }

        assertEquals(TX_A, storedTransactionId("5179"))
        assertEquals("2026-09-19T04:23:17", note("5179")?.signedAt)
    }

    @Test
    fun `markSignedWithTransaction links the transaction`() {
        queue("5179")
        assertNull(storedTransactionId("5179"))

        write { repository.markSigned(TseEntityType.BILL, "5179", laterAt, tseTransactionId = TX_B) }

        assertEquals(TX_B, storedTransactionId("5179"))
        assertEquals("2026-09-19T02:23:17", note("5179")?.signedAt)
    }

    @Test
    fun `markFailed closes the record and clearFailed reopens it`() {
        queue("31")
        write { repository.markFailed(TseEntityType.BILL, "31", laterAt) }

        val failed = assertNotNull(note("31"))
        assertFalse(failed.pending)
        assertTrue(failed.failed)
        assertFalse(failed.abandoned)
        assertNull(failed.signedAt)

        write { repository.clearFailed(TseEntityType.BILL, "31") }

        val reopened = assertNotNull(note("31"))
        assertTrue(reopened.pending)
        assertFalse(reopened.failed)
        // The batch read the export uses agrees.
        assertFalse(write { repository.notesFor(TseEntityType.BILL, listOf("31")) }.getValue("31").failed)
    }

    @Test
    fun `markAbandoned makes it abandoned and not pending`() {
        queue("12", type = TseEntityType.KASSENBUCH, reason = TseLateSigningReason.TSE_ERROR, text = "x")
        write { repository.markAbandoned(TseEntityType.KASSENBUCH, "12", laterAt) }

        val note = assertNotNull(note("12", TseEntityType.KASSENBUCH))

        assertFalse(note.pending)
        assertTrue(note.abandoned)
        assertNull(note.signedAt)
    }

    @Test
    fun `marking a Vorgang that was never queued writes nothing`() {
        write {
            repository.markSigned(TseEntityType.BILL, "404", laterAt, tseTransactionId = TX_A)
            repository.markAbandoned(TseEntityType.BILL, "404", laterAt)
        }

        assertNull(note("404"))
        assertEquals(0L, rowCount())
    }

    @Test
    fun `notesFor over 1201 ids returns exactly the queued ones`() {
        val ids = (0 until 1201).map { "r$it" }
        // Spread across the chunks: the first id, one past the first 500, and the very last.
        val queued = listOf("r0", "r600", "r1200")
        queued.forEach { queue(it) }
        // Queued under another type: must not appear in a BILL lookup even though its id is asked for.
        queue("r5", type = TseEntityType.ORDER)
        // Queued, but not asked for.
        queue("other")

        val notes = write { repository.notesFor(TseEntityType.BILL, ids) }

        assertEquals(queued.toSet(), notes.keys)
        notes.values.forEach { note ->
            assertTrue(note.pending)
            assertEquals("TSE_UNAVAILABLE", note.reasonCode)
            assertEquals("2026-09-19T00:23:17", note.queuedAt)
        }
    }

    @Test
    fun `a sub-second queued and signed time round-trips at microsecond precision on both reads`() {
        val subSecondQueued = LocalDateTime(2026, 9, 19, 0, 23, 17, 123_456_000)
        val subSecondSigned = LocalDateTime(2026, 9, 19, 0, 23, 18, 5_000)
        queue("5180", at = subSecondQueued)
        write { repository.markSigned(TseEntityType.BILL, "5180", subSecondSigned, tseTransactionId = null) }

        val single = assertNotNull(note("5180"))
        val batch = write { repository.notesFor(TseEntityType.BILL, listOf("5180")) }.getValue("5180")

        // Neither the TEXT adapter (SQLite) nor TIMESTAMP (Postgres) may drop or round the fraction.
        assertEquals("2026-09-19T00:23:17.123456", single.queuedAt)
        assertEquals("2026-09-19T00:23:18.000005", single.signedAt)
        assertEquals(single, batch, "the export's batch read agrees with the single read")
    }

    @Test
    fun `a reason text longer than 500 is cut to 500`() {
        val text = (0 until 900).joinToString("") { ('a' + it % 26).toString() }
        queue("8", text = text)

        assertEquals(text.take(500), note("8")?.reasonText)
    }

    @Test
    fun `the same reference under another entity type is a different Vorgang`() {
        queue("7", reason = TseLateSigningReason.TSE_ERROR)

        assertNull(note("7", TseEntityType.ORDER))

        queue("7", type = TseEntityType.ORDER, reason = TseLateSigningReason.PENDING_SWEEP)

        assertEquals("TSE_ERROR", note("7")?.reasonCode)
        assertEquals("PENDING_SWEEP", note("7", TseEntityType.ORDER)?.reasonCode)
        assertEquals(2L, rowCount())
    }

    private companion object {
        const val TX_A = 41L
        const val TX_B = 42L
    }
}
