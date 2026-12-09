package org.example.project.database.engine

import app.cash.sqldelight.db.QueryResult
import app.cash.sqldelight.db.SqlCursor
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import org.example.project.database.BootSeeds
import org.example.project.database.DatabaseBootConfig
import org.example.project.database.DatabaseFactory
import org.example.project.database.ReleaseMarkerSql
import org.example.project.db.EngineKind
import org.example.project.infrastructure.plugins.initDB
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

/**
 * Release notes on SQLite (step 4 T5): every release marker is seeded on a fresh SQLite boot, the stored note columns
 * parse as JSON, a re-seed is idempotent, and no marker carries a PostgreSQL-only token beyond the `'::jsonb` cast.
 */
class ReleaseMarkerSqliteTest {
    @TempDir
    lateinit var dir: File

    @AfterEach
    fun closeFactory() = DatabaseFactory.close()

    private fun <T> query(
        sql: String,
        read: (SqlCursor) -> T,
    ): T =
        DatabaseFactory
            .engine()
            .driver
            .executeQuery(null, sql, { c -> QueryResult.Value(read(c)) }, 0)
            .value

    private fun versions(): List<String> =
        query("SELECT release_version FROM changelog_release ORDER BY release_version") { c ->
            buildList { while (c.next().value) add(c.getString(0)!!) }
        }

    @Test
    fun everyMarkerRunsOnSqlite() {
        initDB(DatabaseBootConfig.Sqlite(File(dir, "demo.db").path))

        val expected = BootSeeds.releaseMarkerScripts().map { it.releaseVersion }.sorted()
        assertTrue(expected.isNotEmpty())
        assertEquals(expected, versions())
        val notes =
            query("SELECT highlights_en, highlights_de, highlights_zh, known_issues_en FROM changelog_release") { c ->
                buildList {
                    while (c.next().value) for (i in 0..3) add(c.getString(i)!!)
                }
            }
        notes.forEach { assertTrue(Json.parseToJsonElement(it) is JsonArray) }
    }

    @Test
    fun noOtherPostgresTokenInAnyMarker() {
        val loader = BootSeeds::class.java.classLoader
        BootSeeds.releaseMarkerScripts().forEach { marker ->
            val sql = loader.getResourceAsStream("db/migration/${marker.script}")!!.use { it.readBytes().decodeToString() }
            ReleaseMarkerSql.forEngine(EngineKind.SQLITE, sql, marker.script)
        }
    }

    @Test
    fun otherPostgresTokenIsRefusedByName() {
        val e = assertFailsWith<IllegalStateException> { ReleaseMarkerSql.forEngine(EngineKind.SQLITE, "SELECT now()", "V1__x.sql") }
        assertTrue(e.message!!.contains("V1__x.sql") && e.message!!.contains("now()"))
    }

    @Test
    fun bareDateLiteralBecomesAReadableTimestampOnSqlite() {
        val sql = "INSERT INTO t VALUES ('v1', '2026-05-11', 'v1.0.10 (2026-05-11) notes')"
        assertEquals(
            "INSERT INTO t VALUES ('v1', '2026-05-11T00:00:00.000000', 'v1.0.10 (2026-05-11) notes')",
            ReleaseMarkerSql.forEngine(EngineKind.SQLITE, sql),
        )
    }

    @Test
    fun seededReleaseDatesAreReadableByTheTimestampAdapter() {
        initDB(DatabaseBootConfig.Sqlite(File(dir, "demo.db").path))
        val dates = query("SELECT release_date FROM changelog_release") { c -> buildList { while (c.next().value) add(c.getString(0)!!) } }
        assertTrue(dates.isNotEmpty())
        dates.forEach { kotlinx.datetime.LocalDateTime.parse(it) }
    }

    @Test
    fun postgresIdentity() {
        val sql = "INSERT INTO t VALUES ('[]'::jsonb) RETURNING x"
        assertEquals(sql, ReleaseMarkerSql.forEngine(EngineKind.POSTGRES, sql))
    }

    @Test
    fun reseedIsIdempotent() {
        val file = File(dir, "demo.db")
        initDB(DatabaseBootConfig.Sqlite(file.path))
        val first = versions()
        DatabaseFactory.close()
        initDB(DatabaseBootConfig.Sqlite(file.path))
        assertEquals(first, versions())
    }
}
