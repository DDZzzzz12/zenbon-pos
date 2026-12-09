package org.example.project.features.tse

import kotlinx.datetime.LocalDateTime
import org.example.project.core.domain.enums.tse.TseEntityType
import org.example.project.core.domain.enums.tse.TseLateSigningReason
import org.example.project.features.tse.data.repository.TseLateSigningRepositoryImpl
import org.example.project.testutils.seed.TestDbScope
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** The Nachsignierung record: first reason wins, signing and abandoning are stamped, never lost. */
@Tag("testdb")
class TseLateSigningRepositoryTest {
    private lateinit var db: TestDbScope

    private val repo by lazy { TseLateSigningRepositoryImpl(db.engine) }
    private val queuedAt = LocalDateTime.parse("2026-09-19T00:23:17")
    private val laterAt = LocalDateTime.parse("2026-09-19T02:23:17")

    @BeforeEach
    fun setup() {
        db = TestDbScope.open()
    }

    @AfterEach
    fun teardown() = db.close()

    @Test
    fun `recordQueued keeps the FIRST reason when the same Vorgang is queued again`() {
        db.seed.write {
            repo.recordQueued(TseEntityType.BILL, "5179", queuedAt, TseLateSigningReason.TSE_UNAVAILABLE, "TSE nicht erreichbar")
            repo.recordQueued(TseEntityType.BILL, "5179", laterAt, TseLateSigningReason.PENDING_SWEEP, "sweep")
        }

        val note = db.seed.write { repo.noteFor(TseEntityType.BILL, "5179") }!!
        assertEquals("TSE_UNAVAILABLE", note.reasonCode)
        assertEquals("TSE nicht erreichbar", note.reasonText)
        assertEquals("2026-09-19T00:23:17", note.queuedAt)
        assertTrue(note.pending)
        assertFalse(note.abandoned)
    }

    @Test
    fun `markSigned turns the note into a permanent signed-late record`() {
        db.seed.write { repo.recordQueued(TseEntityType.BILL, "5179", queuedAt, TseLateSigningReason.TSE_UNAVAILABLE, "x") }
        db.seed.write { repo.markSigned(TseEntityType.BILL, "5179", laterAt, tseTransactionId = null) }

        val note = db.seed.write { repo.noteFor(TseEntityType.BILL, "5179") }!!
        assertFalse(note.pending)
        assertEquals("2026-09-19T02:23:17", note.signedAt)
    }

    @Test
    fun `markAbandoned records a cancelled Nachsignierung`() {
        db.seed.write { repo.recordQueued(TseEntityType.KASSENBUCH, "12", queuedAt, TseLateSigningReason.TSE_ERROR, "x") }
        db.seed.write { repo.markAbandoned(TseEntityType.KASSENBUCH, "12", laterAt) }

        val note = db.seed.write { repo.noteFor(TseEntityType.KASSENBUCH, "12") }!!
        assertFalse(note.pending)
        assertTrue(note.abandoned)
        assertNull(note.signedAt)
    }

    @Test
    fun `the same reference under another entity type is a separate Vorgang`() {
        db.seed.write { repo.recordQueued(TseEntityType.BILL, "7", queuedAt, TseLateSigningReason.TSE_ERROR, "x") }

        assertNull(db.seed.write { repo.noteFor(TseEntityType.ORDER, "7") })
    }

    @Test
    fun `a reason text longer than the column is truncated, not rejected`() {
        db.seed.write { repo.recordQueued(TseEntityType.BILL, "8", queuedAt, TseLateSigningReason.TSE_ERROR, "x".repeat(900)) }

        assertEquals(
            500,
            db.seed
                .write { repo.noteFor(TseEntityType.BILL, "8") }!!
                .reasonText.length,
        )
    }
}
