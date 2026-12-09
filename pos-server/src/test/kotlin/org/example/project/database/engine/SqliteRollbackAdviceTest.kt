package org.example.project.database.engine

import org.example.project.database.SqliteRefusalMessage
import org.example.project.database.SqliteRollbackAdvice
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class SqliteRollbackAdviceTest {
    @TempDir
    lateinit var dir: File

    @Test
    fun `names the real pre-upgrade copy next to the file and does not offer the archive as the way back`() {
        val file = File(dir, "zenbon.db").also { it.writeText("x") }
        val copy = File(dir, "zenbon.db.pre-v142").also { it.writeText("old") }
        File(dir, "zenbon.db.pre-v143.tmp").writeText("partial")
        val text = SqliteRollbackAdvice.text(file, "/backups/pre-update.zip")
        assertTrue(copy.path in text, text)
        assertTrue("cannot be restored into an upgraded file" in text, text)
        assertFalse("pre-v143.tmp" in text, text)
    }

    @Test
    fun `without a copy on disk it describes the naming pattern`() {
        val file = File(dir, "zenbon.db")
        val text = SqliteRollbackAdvice.text(file, "/backups/pre-update.zip")
        assertTrue("${file.path}.pre-v<old schema version>" in text, text)
        assertTrue("<database file>.pre-v" in SqliteRollbackAdvice.text(null, "/b.zip"))
    }

    @Test
    fun `the too-new refusal points at the pre-upgrade copy`() {
        val text = SqliteRefusalMessage.tooNew("/data/zenbon.db", 150, 143)
        assertTrue("/data/zenbon.db.pre-v<Version>" in text, text)
    }
}
