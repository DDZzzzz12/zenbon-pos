package org.example.project.database.engine

import org.example.project.database.SqliteUpgradeCopy
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File
import java.nio.file.Files
import java.nio.file.attribute.PosixFilePermissions
import java.sql.DriverManager
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class SqliteUpgradeCopyTest {
    @TempDir
    lateinit var dir: File

    private fun database(): File {
        val file = File(dir, "zenbon.db")
        DriverManager.getConnection("jdbc:sqlite:${file.absolutePath}").use { c ->
            c.createStatement().use {
                it.execute("CREATE TABLE t (a INTEGER)")
                it.execute("INSERT INTO t VALUES (1)")
                it.execute("PRAGMA user_version = 142")
            }
        }
        return file
    }

    private val posix get() = Files.getFileStore(dir.toPath()).supportsFileAttributeView("posix")

    @Test
    fun `the pre-upgrade copy is owner-only, whatever the source permissions`() {
        assumeTrue(posix, "needs a POSIX file system")
        val file = database()
        Files.setPosixFilePermissions(file.toPath(), PosixFilePermissions.fromString("rw-r--r--"))
        val copy = SqliteUpgradeCopy.make(file.path, 142)
        assertEquals("rw-------", PosixFilePermissions.toString(Files.getPosixFilePermissions(copy.toPath())))
        assertTrue(copy.length() > 0L)
        assertFalse(File(copy.path + ".tmp").exists())
    }

    @Test
    fun `a replaced older copy is owner-only too`() {
        assumeTrue(posix, "needs a POSIX file system")
        val file = database()
        val old = File(file.path + ".pre-v142").also { it.writeText("old") }
        Files.setPosixFilePermissions(old.toPath(), PosixFilePermissions.fromString("rw-rw-rw-"))
        val copy = SqliteUpgradeCopy.make(file.path, 142)
        assertEquals("rw-------", PosixFilePermissions.toString(Files.getPosixFilePermissions(copy.toPath())))
    }

    @Test
    fun `a stale partial file is removed when both copy methods fail`() {
        val notAFile = File(dir, "folder.db").also { it.mkdirs() }
        assertFailsWith<Exception> { SqliteUpgradeCopy.make(notAFile.path, 142) }
        assertFalse(File(notAFile.path + ".pre-v142.tmp").exists())
        assertFalse(File(notAFile.path + ".pre-v142").exists())
    }

    @Test
    fun `the copy of a database at another version is refused and no copy is left`() {
        val file = database()
        assertFailsWith<IllegalStateException> { SqliteUpgradeCopy.make(file.path, 143) }
        assertFalse(File(file.path + ".pre-v143").exists())
        assertFalse(File(file.path + ".pre-v143.tmp").exists())
    }

    @Test
    fun `a path with a space and a hash is copied`() {
        val odd = File(dir, "my dir #1").also { it.mkdirs() }
        val file = File(odd, "z 100%.db")
        DriverManager.getConnection("jdbc:sqlite:${file.absolutePath}").use { c ->
            c.createStatement().use {
                it.execute("CREATE TABLE t (a INTEGER)")
                it.execute("PRAGMA user_version = 142")
            }
        }
        val copy = SqliteUpgradeCopy.make(file.path, 142)
        assertTrue(copy.length() > 0L)
    }
}
