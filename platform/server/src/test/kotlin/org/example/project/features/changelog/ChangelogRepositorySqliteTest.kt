package org.example.project.features.changelog

import app.cash.sqldelight.db.QueryResult
import app.cash.sqldelight.db.SqlCursor
import kotlinx.coroutines.runBlocking
import kotlinx.datetime.TimeZone
import kotlinx.datetime.toInstant
import kotlinx.datetime.toLocalDateTime
import org.example.project.db.DatabaseEngine
import org.example.project.db.adapters.LocalDateTimeTextAdapter
import org.example.project.db.sqlite.SqliteDrivers
import org.example.project.db.sqlite.SqliteEngine
import org.example.project.db.testing.SqliteTestFile
import org.example.project.platform.db.PlatformDatabase
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.time.Duration.Companion.seconds

/** Runs [ChangelogRepositoryContract] on SQLite: a fresh file database per test, opened as the server opens it. */
class ChangelogRepositorySqliteTest : ChangelogRepositoryContract() {
    private lateinit var file: SqliteTestFile

    override fun newEngine(): DatabaseEngine {
        file = SqliteTestFile()
        val engine = SqliteEngine(SqliteDrivers.openFile(file.path))
        PlatformDatabase.Schema.create(engine.driver)
        return engine
    }

    override fun afterEngineClosed() = file.close()

    /**
     * SQLite stores timestamps as text, so `ORDER BY created_at` is text order. A value the column default
     * stamped and one the adapter wrote must share one fixed-width form, or text order stops being time
     * order (`2026-11-04 10:00:05` sorts before `2026-11-04T10:00:04.000000`: a space is below `T`).
     */
    @Test
    fun `a default-stamped created_at and adapter-stamped ones order by time as text`() {
        insert("default", createdAt = null)
        val stamped = LocalDateTimeTextAdapter.decode(textColumn("SELECT created_at FROM changelog_release"))
        val instant = stamped.toInstant(TimeZone.UTC)
        insert("earlier", LocalDateTimeTextAdapter.encode((instant - 1.seconds).toLocalDateTime(TimeZone.UTC)))
        insert("later", LocalDateTimeTextAdapter.encode((instant + 1.seconds).toLocalDateTime(TimeZone.UTC)))

        val byText = textColumns("SELECT release_version FROM changelog_release ORDER BY created_at")
        assertEquals(listOf("earlier", "default", "later"), byText, "text order of created_at must be time order")
    }

    private fun insert(
        version: String,
        createdAt: String?,
    ) = runBlocking {
        engine.transactor.run(write = true) {
            val columns = if (createdAt == null) "" else ", created_at"
            val values = if (createdAt == null) "" else ", ?"
            engine.driver.execute(
                null,
                "INSERT INTO changelog_release(release_version, title_en, title_de, title_zh, summary_en, summary_de, summary_zh, " +
                    "highlights_en, highlights_de, highlights_zh, known_issues_en, known_issues_de, known_issues_zh$columns) " +
                    "VALUES (?, 't', 't', 't', 's', 's', 's', '[]', '[]', '[]', '[]', '[]', '[]'$values)",
                if (createdAt == null) 1 else 2,
            ) {
                bindString(0, version)
                if (createdAt != null) bindString(1, createdAt)
            }
        }
    }

    private fun textColumn(sql: String): String = textColumns(sql).single()

    private fun textColumns(sql: String): List<String> =
        runBlocking {
            engine.transactor.run {
                val rows = { cursor: SqlCursor ->
                    val out = mutableListOf<String>()
                    while (cursor.next().value) out += cursor.getString(0)!!
                    QueryResult.Value(out)
                }
                engine.driver.executeQuery(null, sql, rows, 0).value
            }
        }
}
