package org.example.project.database.engine

import app.cash.sqldelight.db.QueryResult
import io.ktor.server.config.MapApplicationConfig
import org.example.project.database.DatabaseBootConfig
import org.example.project.database.DatabaseFactory
import org.example.project.database.DatabaseSchemaVersion
import org.example.project.database.DriftReportHolder
import org.example.project.database.EmbeddedDatabaseManager
import org.example.project.database.InstallationSqliteSchema
import org.example.project.database.boot.StartupRefused
import org.example.project.db.EngineKind
import org.example.project.infrastructure.plugins.initDB
import org.example.project.utils.config.AppConfig
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File
import java.sql.DriverManager
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * `initDB` on the SQLite engine (step 4 T3): a fresh file is created from `InstallationSqliteSchema`, seeded, and
 * served; a second boot on the same file changes nothing; refused files and failed seeds leave nothing open. Never
 * reads `pos.test.engine`: the engine is the explicit [DatabaseBootConfig.Sqlite].
 */
class SqliteBootTest {
    @TempDir
    lateinit var dir: File

    @AfterEach
    fun closeFactory() = DatabaseFactory.close()

    private fun count(table: String): Long =
        DatabaseFactory
            .engine()
            .driver
            .executeQuery(null, "SELECT COUNT(*) FROM $table", { c -> QueryResult.Value(if (c.next().value) c.getLong(0)!! else 0L) }, 0)
            .value

    private fun <T> jdbc(
        file: File,
        block: (java.sql.Statement) -> T,
    ): T = DriverManager.getConnection("jdbc:sqlite:${file.absolutePath}").use { c -> c.createStatement().use(block) }

    private fun seedCounts(): List<Long> =
        listOf("location_types", "permission_group", "permission_group_capability", "employees", "employee_permission_group").map(::count)

    @Test
    fun freshSqliteBootSeedsAndServes() {
        val file = File(dir, "demo.db")
        initDB(DatabaseBootConfig.Sqlite(file.path))

        assertEquals(EngineKind.SQLITE, DatabaseFactory.kind())
        assertTrue(DatabaseFactory.isInitialized())
        // The engine-neutral rows of fresh-install-seed-rows.snapshot.txt ("empty install").
        assertEquals(listOf(5L, 7L, 342L, 1L, 1L), seedCounts())
        assertNull(DriftReportHolder.current())
        DatabaseFactory.close()
        jdbc(file) { s ->
            s.executeQuery("SELECT COUNT(*) FROM sqlite_master WHERE name = 'flyway_schema_history'").use {
                it.next()
                assertEquals(0, it.getInt(1))
            }
            s.executeQuery("PRAGMA user_version").use {
                it.next()
                assertEquals(DatabaseSchemaVersion.CURRENT, it.getInt(1))
            }
        }
    }

    @Test
    fun secondBootIsIdempotent() {
        val file = File(dir, "demo.db")
        initDB(DatabaseBootConfig.Sqlite(file.path))
        val first = seedCounts()
        DatabaseFactory.close()

        initDB(DatabaseBootConfig.Sqlite(file.path))
        assertTrue(DatabaseFactory.isInitialized())
        assertEquals(first, seedCounts())
    }

    @Test
    fun noPostgresMachineryStarts() {
        // No database.postgresql / database.embedded section at all: a Postgres-ish read would throw.
        val config = AppConfig(MapApplicationConfig("database.engine" to "sqlite", "database.sqlite.path" to File(dir, "c.db").path))
        initDB(configLoader = { config })

        assertEquals(EngineKind.SQLITE, DatabaseFactory.kind())
        assertNull(EmbeddedDatabaseManager.instance)
    }

    @Test
    fun lazyDefaultNotEvaluatedWhenInitialised() {
        initDB(DatabaseBootConfig.Sqlite(File(dir, "demo.db").path))
        // Already initialised: a repeat no-argument call must not read the configuration at all.
        initDB(configLoader = { error("the configuration must not be read when the factory is initialised") })
        assertEquals(EngineKind.SQLITE, DatabaseFactory.kind())
    }

    @Test
    fun failedSeedClosesFactory() {
        val file = File(dir, "demo.db")
        initDB(DatabaseBootConfig.Sqlite(file.path))
        DatabaseFactory.close()
        // Same version, but a seed target is gone: the seeds fail after the file was opened.
        jdbc(file) { it.execute("PRAGMA foreign_keys = OFF") }
        jdbc(file) { it.execute("DROP TABLE location_types") }

        assertFailsWith<Exception> { initDB(DatabaseBootConfig.Sqlite(file.path)) }
        assertFalse(DatabaseFactory.isInitialized())
    }

    @Test
    fun refusedFileLeavesNothingOpen() {
        val file = File(dir, "old.db")
        jdbc(file) {
            it.execute("CREATE TABLE t (x INTEGER)")
            it.execute("PRAGMA user_version = ${InstallationSqliteSchema.BASELINE_VERSION - 1}")
        }
        val before = file.readBytes()

        assertFailsWith<StartupRefused> { initDB(DatabaseBootConfig.Sqlite(file.path)) }
        assertFalse(DatabaseFactory.isInitialized())
        assertContentEquals(before, file.readBytes())
    }
}
