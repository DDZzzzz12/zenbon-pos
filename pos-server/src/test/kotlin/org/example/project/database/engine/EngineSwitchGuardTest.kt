package org.example.project.database.engine

import org.example.project.database.DatabaseFactory
import org.example.project.database.EngineSwitchGuard
import org.example.project.database.SqliteRefusalMessage
import org.example.project.database.boot.StartupRefused
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** S14 and S15: switching `DATABASE_ENGINE` must not start an empty database next to the other engine's data. */
class EngineSwitchGuardTest {
    @TempDir
    lateinit var dir: File

    @AfterEach
    fun closeFactory() = DatabaseFactory.close()

    private fun postgresDir(withData: Boolean): File =
        File(dir, ".data/postgresql").also {
            if (withData) {
                it.mkdirs()
                File(it, "postgresql.conf").writeText("x")
            }
        }

    private fun sqliteFile(withData: Boolean): File =
        File(dir, ".data/sqlite/zenbon.db").also {
            if (withData) {
                it.parentFile.mkdirs()
                it.writeText("data")
            }
        }

    @Test
    fun `sqlite with an empty file next to postgres data is refused with S14 and nothing is changed`() {
        val pg = postgresDir(withData = true)
        val file = sqliteFile(withData = false)
        val e = assertFailsWith<StartupRefused> { EngineSwitchGuard.checkBeforeSqlite(file, pg) }
        assertEquals(SqliteRefusalMessage.sqliteBesidePostgresData(file.path, pg.path), e.message)
        assertFalse(file.exists())
        assertEquals(listOf("postgresql.conf"), pg.list()!!.toList())
    }

    @Test
    fun `sqlite with its own data is not refused even next to postgres data`() {
        EngineSwitchGuard.checkBeforeSqlite(sqliteFile(withData = true), postgresDir(withData = true))
    }

    @Test
    fun `a fresh install or an empty postgres directory does not refuse sqlite`() {
        EngineSwitchGuard.checkBeforeSqlite(sqliteFile(withData = false), postgresDir(withData = false))
        val empty = File(dir, "empty-pg").also { it.mkdirs() }
        EngineSwitchGuard.checkBeforeSqlite(sqliteFile(withData = false), empty)
    }

    @Test
    fun `embedded postgres with an empty data directory next to a sqlite file is refused with S15`() {
        val pg = postgresDir(withData = false)
        val file = sqliteFile(withData = true)
        val e = assertFailsWith<StartupRefused> { EngineSwitchGuard.checkBeforeEmbeddedPostgres(pg, file) }
        assertEquals(SqliteRefusalMessage.postgresBesideSqliteData(pg.path, file.path), e.message)
        assertEquals("data", file.readText())
        assertFalse(pg.exists())
    }

    @Test
    fun `postgres with its own data or a fresh install is not refused`() {
        EngineSwitchGuard.checkBeforeEmbeddedPostgres(postgresDir(withData = true), sqliteFile(withData = true))
        EngineSwitchGuard.checkBeforeEmbeddedPostgres(postgresDir(withData = false), sqliteFile(withData = false))
        val zero = File(dir, "zero.db").also { it.createNewFile() }
        EngineSwitchGuard.checkBeforeEmbeddedPostgres(postgresDir(withData = false), zero)
    }

    @Test
    fun `the default postgres directory sits under the app data directory and a configured one wins`() {
        assertEquals(File(dir, ".data/postgresql"), EngineSwitchGuard.postgresDataDirectory("", dir.path))
        assertEquals(File("/custom/pg"), EngineSwitchGuard.postgresDataDirectory(" /custom/pg ", dir.path))
    }

    @Test
    fun `the real sqlite boot path refuses and leaves no database behind`() {
        postgresDir(withData = true)
        val e = assertFailsWith<StartupRefused> { DatabaseFactory.initSqlite("", dir.path) }
        assertTrue("PostgreSQL-Datenverzeichnis" in e.message!!)
        assertFalse(DatabaseFactory.isInitialized())
        assertFalse(File(dir, ".data/sqlite/zenbon.db").exists())
    }

    @Test
    fun `the real sqlite boot path honours a configured postgres data directory`() {
        val custom = File(dir, "elsewhere").also { it.mkdirs() }
        File(custom, "PG_VERSION").writeText("16")
        assertFailsWith<StartupRefused> { DatabaseFactory.initSqlite("", dir.path, postgresDataDirectory = custom.path) }
        // the default location holds nothing, so without the configured directory the boot is free to create the file
        DatabaseFactory.initSqlite("", dir.path)
        assertTrue(DatabaseFactory.isInitialized())
    }
}
