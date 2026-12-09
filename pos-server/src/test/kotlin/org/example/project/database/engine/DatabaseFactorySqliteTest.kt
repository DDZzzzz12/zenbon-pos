package org.example.project.database.engine

import org.example.project.database.DatabaseFactory
import org.example.project.database.DatabaseSchemaVersion
import org.example.project.database.InstallationSqliteSchema
import org.example.project.database.SqliteRefusalMessage
import org.example.project.database.boot.StartupRefused
import org.example.project.db.EngineKind
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File
import java.sql.DriverManager
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class DatabaseFactorySqliteTest {
    @TempDir
    lateinit var dir: File

    @AfterEach
    fun closeFactory() = DatabaseFactory.close()

    private fun <T> jdbc(
        file: File,
        block: (java.sql.Statement) -> T,
    ): T = DriverManager.getConnection("jdbc:sqlite:${file.absolutePath}").use { c -> c.createStatement().use(block) }

    private fun userVersion(file: File): Int =
        jdbc(file) { s ->
            s.executeQuery("PRAGMA user_version").use {
                it.next()
                it.getInt(1)
            }
        }

    @Test
    fun zeroByteFileIsFresh() {
        val file = File(dir, "zero.db").also { it.createNewFile() }
        DatabaseFactory.initSqlite(file.path, dir.path)
        assertEquals(EngineKind.SQLITE, DatabaseFactory.kind())
        assertTrue(DatabaseFactory.isInitialized())
        DatabaseFactory.close()
        assertEquals(DatabaseSchemaVersion.CURRENT, userVersion(file))
    }

    @Test
    fun foreignFileWithTablesRefused() {
        val file = File(dir, "foreign.db")
        jdbc(file) { it.execute("CREATE TABLE x (a INTEGER)") }
        val before = file.readBytes()
        val e = assertFailsWith<StartupRefused> { DatabaseFactory.initSqlite(file.path, dir.path) }
        assertEquals(SqliteRefusalMessage.foreignFile(file.absolutePath), e.message)
        assertFalse(DatabaseFactory.isInitialized())
        assertTrue(before.contentEquals(file.readBytes()))
    }

    @Test
    fun otherVersionRefused() {
        val file = File(dir, "v.db")
        DatabaseFactory.initSqlite(file.path, dir.path)
        DatabaseFactory.close()
        jdbc(file) { it.execute("PRAGMA user_version=141") }
        val before = file.readBytes()
        val e = assertFailsWith<StartupRefused> { DatabaseFactory.initSqlite(file.path, dir.path) }
        assertEquals(SqliteRefusalMessage.tooOld(file.absolutePath, 141, InstallationSqliteSchema.BASELINE_VERSION), e.message)
        assertTrue(e.message!!.contains("Datenbankversion 141"))
        assertFalse(DatabaseFactory.isInitialized())
        assertTrue(before.contentEquals(file.readBytes()))
    }

    @Test
    fun secondOpenKeepsRows() {
        val file = File(dir, "keep.db")
        DatabaseFactory.initSqlite(file.path, dir.path)
        DatabaseFactory.close()
        jdbc(file) {
            it.execute("CREATE TABLE zz_marker (v TEXT)")
            it.execute("INSERT INTO zz_marker VALUES ('kept')")
        }
        DatabaseFactory.initSqlite(file.path, dir.path)
        DatabaseFactory.close()
        assertEquals(
            "kept",
            jdbc(file) { s ->
                s.executeQuery("SELECT v FROM zz_marker").use {
                    it.next()
                    it.getString(1)
                }
            },
        )
        assertEquals(DatabaseSchemaVersion.CURRENT, userVersion(file))
    }

    @Test
    fun closeIsIdempotentAndCheckpointsWal() {
        val file = File(dir, "wal.db")
        DatabaseFactory.initSqlite(file.path, dir.path)
        DatabaseFactory.close()
        DatabaseFactory.close()
        val wal = File(file.path + "-wal")
        assertTrue(!wal.exists() || wal.length() == 0L, "wal must be checkpointed, was ${wal.length()}")
        assertFalse(DatabaseFactory.isInitialized())
    }

    @Test
    fun getDataSourceExplainsSqlite() {
        DatabaseFactory.initSqlite(File(dir, "ds.db").path, dir.path)
        val e = assertFailsWith<IllegalStateException> { DatabaseFactory.getDataSource() }
        assertTrue(e.message!!.contains("SQLite"))
    }

    @Test
    fun newFileIsOwnerOnly() {
        val file = File(dir, "perm.db")
        DatabaseFactory.initSqlite(file.path, dir.path)
        val perms =
            java.nio.file.Files
                .getPosixFilePermissions(file.toPath())
        assertEquals(
            java.nio.file.attribute.PosixFilePermissions
                .fromString("rw-------"),
            perms,
        )
    }
}
