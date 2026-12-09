package org.example.project.database.engine

import org.example.project.database.DatabaseFactory
import org.example.project.database.DatabaseSchemaVersion
import org.example.project.database.InstallationSqliteSchema
import org.example.project.database.SqliteRefusalMessage
import org.example.project.database.boot.StartupRefused
import org.example.project.db.sqlite.SqliteMigrationStep
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File
import java.sql.DriverManager
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** The SQLite upgrade on boot (step 6 T3), with synthetic step chains injected through `initSqlite`. */
class SqliteUpgradeBootTest {
    @TempDir
    lateinit var dir: File

    @AfterEach
    fun closeFactory() = DatabaseFactory.close()

    private val base = InstallationSqliteSchema.BASELINE_VERSION

    private fun <T> jdbc(
        file: File,
        block: (java.sql.Statement) -> T,
    ): T = DriverManager.getConnection("jdbc:sqlite:${file.absolutePath}").use { c -> c.createStatement().use(block) }

    private fun scalar(
        file: File,
        sql: String,
    ): String =
        jdbc(file) { s ->
            s.executeQuery(sql).use {
                it.next()
                it.getString(1)
            }
        }

    private fun userVersion(file: File): Int = scalar(file, "PRAGMA user_version").toInt()

    private fun step(
        version: Int,
        vararg sql: String,
    ) = SqliteMigrationStep(version, "synthetic", sql.toList())

    private fun hasExtra(file: File): Boolean = scalar(file, "SELECT count(*) FROM pragma_table_info('zz_marker') WHERE name = 'extra'").toInt() == 1

    /**
     * An installation file stamped at the baseline version, holding one extra marker row. A fresh file is created at
     * `DatabaseSchemaVersion.CURRENT` and stamped down, so the tests only exercise the synthetic steps they pass and
     * never depend on what the real steps above the baseline change.
     */
    private fun baselineFile(name: String): File {
        val file = currentFile(name)
        jdbc(file) { it.execute("PRAGMA user_version = $base") }
        assertEquals(base, userVersion(file))
        jdbc(file) {
            it.execute("CREATE TABLE zz_marker (v TEXT)")
            it.execute("INSERT INTO zz_marker VALUES ('kept')")
        }
        return file
    }

    /** A fresh installation file at `DatabaseSchemaVersion.CURRENT`. */
    private fun currentFile(name: String): File {
        val file = File(dir, name)
        DatabaseFactory.initSqlite(file.path, dir.path)
        DatabaseFactory.close()
        assertEquals(DatabaseSchemaVersion.CURRENT, userVersion(file))
        return file
    }

    private fun copyOf(
        file: File,
        from: Int,
    ) = File(file.path + ".pre-v$from")

    @Test
    fun `a file at the baseline version is upgraded on boot and keeps its rows`() {
        val file = baselineFile("up.db")
        val steps = listOf(step(base + 1, "ALTER TABLE zz_marker ADD COLUMN extra TEXT"))
        DatabaseFactory.initSqlite(file.path, dir.path, steps, base + 1)
        DatabaseFactory.close()
        assertEquals(base + 1, userVersion(file))
        assertEquals("kept", scalar(file, "SELECT v FROM zz_marker"))
        assertTrue(hasExtra(file))
        val copy = copyOf(file, base)
        assertTrue(copy.exists(), "pre-upgrade copy missing")
        assertEquals(base, userVersion(copy))
        assertEquals("kept", scalar(copy, "SELECT v FROM zz_marker"))
        assertFalse(hasExtra(copy))
    }

    @Test
    fun `a failing step refuses the start with S13 and leaves the file untouched`() {
        val file = baselineFile("fail.db")
        val steps = listOf(step(base + 1, "ALTER TABLE zz_marker ADD COLUMN extra TEXT", "THIS IS NOT SQL"))
        val e = assertFailsWith<StartupRefused> { DatabaseFactory.initSqlite(file.path, dir.path, steps, base + 1) }
        assertTrue(e.message!!.startsWith("Der Server wurde nicht gestartet. Die Aktualisierung der SQLite-Datei"), e.message)
        assertTrue(e.message!!.contains(copyOf(file, base).path), e.message)
        assertTrue(e.message!!.contains("von Version $base auf ${base + 1}"), e.message)
        assertFalse(DatabaseFactory.isInitialized())
        assertEquals(base, userVersion(file))
        assertFalse(hasExtra(file))
        assertEquals("kept", scalar(file, "SELECT v FROM zz_marker"))
        assertTrue(copyOf(file, base).exists())
    }

    @Test
    fun `a failing pre-upgrade copy refuses the start with S16 and leaves the file untouched`() {
        val file = baselineFile("nocopy.db")
        val before = file.readBytes()
        val e =
            assertFailsWith<StartupRefused> {
                InstallationSqliteSchema.open(file.path, listOf(step(base + 1, "ALTER TABLE zz_marker ADD COLUMN extra TEXT")), base + 1) { _, _ ->
                    throw java.io.IOException("No space left on device")
                }
            }
        assertTrue(e.message!!.startsWith("Der Server wurde nicht gestartet. Die Kopie vor der Aktualisierung der SQLite-Datei"), e.message)
        assertTrue(e.message!!.contains("No space left on device"), e.message)
        assertTrue(e.message!!.contains("Die Datei wurde nicht verändert"), e.message)
        assertEquals(base, userVersion(file))
        assertTrue(before.contentEquals(file.readBytes()))
    }

    @Test
    fun `a file newer than the server is refused with S12 without being modified`() {
        val file = baselineFile("new.db")
        jdbc(file) { it.execute("PRAGMA user_version = ${base + 5}") }
        val before = file.readBytes()
        val e = assertFailsWith<StartupRefused> { DatabaseFactory.initSqlite(file.path, dir.path, emptyList(), base + 1) }
        assertEquals(SqliteRefusalMessage.tooNew(file.absolutePath, base + 5, base + 1), e.message)
        assertTrue(e.message!!.contains("Datenbankversion ${base + 5}") && e.message!!.contains("nur bis ${base + 1}"))
        assertFalse(DatabaseFactory.isInitialized())
        assertTrue(before.contentEquals(file.readBytes()))
        assertTrue(dir.listFiles()!!.none { it.name.contains(".pre-v") })
    }

    @Test
    fun `a file below the baseline is refused with the reworded S4`() {
        val file = baselineFile("old.db")
        jdbc(file) { it.execute("PRAGMA user_version = ${base - 1}") }
        val before = file.readBytes()
        val e = assertFailsWith<StartupRefused> { DatabaseFactory.initSqlite(file.path, dir.path) }
        assertEquals(SqliteRefusalMessage.tooOld(file.absolutePath, base - 1, base), e.message)
        assertTrue(e.message!!.contains("die älteste Version, die dieser Server aktualisieren kann, ist $base"))
        assertTrue(before.contentEquals(file.readBytes()))
    }

    @Test
    fun `a file at the current version boots without making a copy`() {
        val file = currentFile("cur.db")
        DatabaseFactory.initSqlite(file.path, dir.path)
        DatabaseFactory.close()
        assertTrue(dir.listFiles()!!.none { it.name.contains(".pre-v") })
    }

    @Test
    fun `a foreign file with tables and no version is still refused with S5`() {
        val file = File(dir, "foreign.db")
        jdbc(file) { it.execute("CREATE TABLE x (a INTEGER)") }
        val e = assertFailsWith<StartupRefused> { DatabaseFactory.initSqlite(file.path, dir.path, emptyList(), base + 1) }
        assertEquals(SqliteRefusalMessage.foreignFile(file.absolutePath), e.message)
    }

    @Test
    fun `a second boot after an upgrade is a no-op`() {
        val file = baselineFile("twice.db")
        val steps = listOf(step(base + 1, "ALTER TABLE zz_marker ADD COLUMN extra TEXT"))
        DatabaseFactory.initSqlite(file.path, dir.path, steps, base + 1)
        DatabaseFactory.close()
        val copy = copyOf(file, base)
        val stamp = copy.lastModified()
        DatabaseFactory.initSqlite(file.path, dir.path, steps, base + 1)
        DatabaseFactory.close()
        assertEquals(1, dir.listFiles()!!.count { it.name.contains(".pre-v") })
        assertEquals(stamp, copy.lastModified())
        assertEquals(base + 1, userVersion(file))
    }

    @Test
    fun `only the latest copy per from-version is kept`() {
        val file = baselineFile("latest.db")
        copyOf(file, base).writeText("stale copy")
        DatabaseFactory.initSqlite(file.path, dir.path, listOf(step(base + 1)), base + 1)
        DatabaseFactory.close()
        val copy = copyOf(file, base)
        assertEquals(base, userVersion(copy))
        assertEquals("kept", scalar(copy, "SELECT v FROM zz_marker"))
        assertEquals(1, dir.listFiles()!!.count { it.name.contains(".pre-v") })
    }
}
