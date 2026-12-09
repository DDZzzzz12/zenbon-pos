package org.example.project.database.engine

import org.example.project.database.SqliteLocation
import org.example.project.database.SqliteRefusalMessage
import org.example.project.database.boot.StartupRefused
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

class SqliteLocationTest {
    @TempDir
    lateinit var dir: File

    @Test
    fun blankPathUsesStandardLocation() {
        val file = SqliteLocation.resolve("  ", dir.path)
        assertEquals(File(dir, ".data/sqlite/zenbon.db").absoluteFile, file)
        assertTrue(file.parentFile.isDirectory)
    }

    @Test
    fun configuredPathCreatesParentDirectory() {
        val file = SqliteLocation.resolve(File(dir, "a/b/x.db").path, dir.path)
        assertTrue(file.parentFile.isDirectory)
    }

    @Test
    fun directoryInsteadOfFileRefused() {
        val e = assertFailsWith<StartupRefused> { SqliteLocation.resolve(dir.path, dir.path) }
        assertEquals(SqliteRefusalMessage.unusable(dir.absolutePath, "it is a directory"), e.message)
        assertTrue(e.message!!.contains(dir.absolutePath))
    }

    @Test
    fun readOnlyParentRefused() {
        val parent = File(dir, "ro").also { it.mkdirs() }
        parent.setWritable(false)
        try {
            assumeTrue(!parent.canWrite(), "running with rights that ignore directory permissions")
            val e = assertFailsWith<StartupRefused> { SqliteLocation.resolve(File(parent, "x.db").path, dir.path) }
            assertTrue(e.message!!.contains("nicht angelegt oder geöffnet"))
        } finally {
            parent.setWritable(true)
        }
    }
}
