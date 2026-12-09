package org.example.project.features.update

import app.cash.sqldelight.db.QueryResult
import app.cash.sqldelight.db.SqlCursor
import org.example.project.db.DatabaseEngine
import org.example.project.db.adapters.InstantTextAdapter
import org.example.project.db.sqlite.SqliteDrivers
import org.example.project.db.sqlite.SqliteEngine
import org.example.project.db.testing.SqliteTestFile
import org.example.project.platform.db.PlatformDatabase
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.time.Duration.Companion.microseconds

/** Runs [UpdateSettingsRepositoryContract] on SQLite: a fresh file database per test, opened as the server opens it. */
class UpdateSettingsRepositorySqliteTest : UpdateSettingsRepositoryContract() {
    private lateinit var file: SqliteTestFile

    override fun newEngine(): DatabaseEngine {
        file = SqliteTestFile()
        val engine = SqliteEngine(SqliteDrivers.openFile(file.path))
        PlatformDatabase.Schema.create(engine.driver)
        return engine
    }

    override fun afterEngineClosed() = file.close()

    /**
     * The `updated_at` default must be stored in the adapter's fixed-width form (six fraction digits, `Z`),
     * or text comparison disagrees with time order: `…:04.457Z` sorts after `…:04.457100Z` (`Z` is above
     * every digit) although it is the earlier instant.
     */
    @Test
    fun `a default-stamped updated_at compares with adapter-stamped values by time as text`() {
        write { insertRowWithDefaults() }
        val stamped = InstantTextAdapter.decode(textOf("SELECT updated_at FROM update_settings"))
        val later = InstantTextAdapter.encode(stamped + 100.microseconds)
        val earlier = InstantTextAdapter.encode(stamped - 100.microseconds)

        assertEquals("1", textOf("SELECT CAST(updated_at < '$later' AS TEXT) FROM update_settings"), "default vs later $later")
        assertEquals("1", textOf("SELECT CAST(updated_at > '$earlier' AS TEXT) FROM update_settings"), "default vs earlier $earlier")
    }

    private fun insertRowWithDefaults() = engine.driver.execute(null, "INSERT INTO update_settings (id) VALUES (1)", 0)

    private fun textOf(sql: String): String =
        write {
            val one = { cursor: SqlCursor ->
                cursor.next()
                QueryResult.Value(cursor.getString(0)!!)
            }
            engine.driver.executeQuery(null, sql, one, 0).value
        }
}
