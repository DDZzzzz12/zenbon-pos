package org.example.project.features.fiscalgolden

import org.example.project.db.EngineKind
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

/** Goldens are recorded from the Postgres leg only; the SQLite leg may never write one. */
class GoldenFilesRecordGuardTest {
    @Test
    fun `Postgres records when asked and does not otherwise`() {
        assertTrue(GoldenFiles.recording(recordRequested = true, engine = EngineKind.POSTGRES))
        assertEquals(false, GoldenFiles.recording(recordRequested = false, engine = EngineKind.POSTGRES))
    }

    @Test
    fun `SQLite compares only and refuses a record request`() {
        assertEquals(false, GoldenFiles.recording(recordRequested = false, engine = EngineKind.SQLITE))
        val failure = assertFailsWith<IllegalStateException> { GoldenFiles.recording(recordRequested = true, engine = EngineKind.SQLITE) }
        assertTrue(failure.message!!.contains("only from the Postgres leg"))
    }
}
