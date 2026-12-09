package org.example.project.database.engine

import io.ktor.server.config.MapApplicationConfig
import org.example.project.database.DatabaseBootConfig
import org.example.project.database.DatabaseEngineSetting
import org.example.project.database.DatabaseMode
import org.example.project.database.SqliteRefusalMessage
import org.example.project.database.boot.StartupRefused
import org.example.project.utils.config.AppConfig
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

class DatabaseEngineSettingTest {
    private fun config(
        engine: String? = null,
        mode: String = "embedded",
        sqlitePath: String? = null,
    ): AppConfig {
        val values = mutableListOf("database.mode" to mode)
        engine?.let { values += "database.engine" to it }
        sqlitePath?.let { values += "database.sqlite.path" to it }
        return AppConfig(MapApplicationConfig(*values.toTypedArray()))
    }

    @Test
    fun defaultIsPostgres() {
        assertEquals(DatabaseBootConfig.Postgres(DatabaseMode.EMBEDDED), DatabaseEngineSetting.resolve(config(), emptyMap()))
        assertEquals(
            DatabaseBootConfig.Postgres(DatabaseMode.EMBEDDED),
            DatabaseEngineSetting.resolve(config(engine = "postgres"), emptyMap()),
        )
    }

    @Test
    fun emptyValueMeansDefault() {
        listOf("", "  ").forEach {
            assertEquals(DatabaseBootConfig.Postgres(DatabaseMode.EMBEDDED), DatabaseEngineSetting.resolve(config(engine = it), emptyMap()))
        }
    }

    @Test
    fun caseAndBlanksTolerated() {
        assertEquals(DatabaseBootConfig.Sqlite(""), DatabaseEngineSetting.resolve(config(engine = " SQLite "), emptyMap()))
    }

    @Test
    fun unknownValueRefused() {
        listOf("sqlite3", "mysql", "postgresql").forEach { value ->
            val e = assertFailsWith<StartupRefused> { DatabaseEngineSetting.resolve(config(engine = value), emptyMap()) }
            assertEquals(SqliteRefusalMessage.unknownEngine(value), e.message)
            assertTrue(e.message!!.contains("„$value“"))
        }
    }

    @Test
    fun sqliteWithExternalEnvRefused() {
        val e =
            assertFailsWith<StartupRefused> {
                DatabaseEngineSetting.resolve(config(engine = "sqlite", mode = "external"), mapOf("DATABASE_MODE" to "external"))
            }
        assertEquals(SqliteRefusalMessage.externalMode(), e.message)
    }

    @Test
    fun sqliteIgnoresEmbeddedMode() {
        assertEquals(
            DatabaseBootConfig.Sqlite("/tmp/x.db"),
            DatabaseEngineSetting.resolve(config(engine = "sqlite", sqlitePath = "/tmp/x.db"), emptyMap()),
        )
    }

    @Test
    fun sqliteWithEnvEmbeddedAccepted() {
        assertEquals(
            DatabaseBootConfig.Sqlite(""),
            DatabaseEngineSetting.resolve(config(engine = "sqlite"), mapOf("DATABASE_MODE" to "embedded")),
        )
    }

    @Test
    fun postgresExternalKeepsMode() {
        assertEquals(
            DatabaseBootConfig.Postgres(DatabaseMode.EXTERNAL),
            DatabaseEngineSetting.resolve(config(mode = "external"), mapOf("DATABASE_MODE" to "external")),
        )
    }
}
