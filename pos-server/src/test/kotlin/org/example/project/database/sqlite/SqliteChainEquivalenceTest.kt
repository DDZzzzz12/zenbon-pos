package org.example.project.database.sqlite

import app.cash.sqldelight.db.QueryResult
import app.cash.sqldelight.db.SqlDriver
import org.example.project.database.DatabaseSchemaVersion
import org.example.project.database.InstallationSqliteSchema
import org.example.project.database.SqliteMigrationResources
import org.example.project.db.sqlite.SqliteDrivers
import org.example.project.db.sqlite.SqliteMigrationChain
import org.example.project.db.sqlite.SqliteMigrationStep
import org.example.project.db.testing.SqliteTestFile
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull

class SqliteChainEquivalenceTest {
    private fun baselineStatements(): List<String> {
        val url = assertNotNull(javaClass.classLoader.getResource("sqlite-baseline/schema-v142.sql"), "frozen baseline missing")
        return SqliteMigrationResources.split(url.readText())
    }

    private fun scalar(
        driver: SqlDriver,
        sql: String,
    ): Long = driver.executeQuery(null, sql, { c -> QueryResult.Value(if (c.next().value) c.getLong(0) ?: 0L else 0L) }, 0).value

    private fun rows(
        driver: SqlDriver,
        sql: String,
        columns: Int,
    ): List<String> =
        driver
            .executeQuery(
                null,
                sql,
                { c ->
                    val out = mutableListOf<String>()
                    while (c.next().value) out += (0 until columns).joinToString("|") { c.getString(it).orEmpty() }
                    QueryResult.Value(out)
                },
                0,
            ).value

    private fun normalize(sql: String): String = sql.replace(Regex("--[^\n]*"), " ").replace(Regex("\\s+"), " ").trim()

    /** Everything structural about the file: schema objects (with normalized SQL) and each table's foreign keys. */
    private fun describe(driver: SqlDriver): List<String> {
        val master =
            rows(driver, "SELECT type, name, tbl_name, IFNULL(sql, '') FROM sqlite_master WHERE name NOT LIKE 'sqlite_%'", 4)
                .map { row ->
                    val parts = row.split("|", limit = 4)
                    "${parts[0]}|${parts[1]}|${parts[2]}|${normalize(parts[3])}"
                }
        val tables = rows(driver, "SELECT name FROM sqlite_master WHERE type = 'table' AND name NOT LIKE 'sqlite_%'", 1)
        val foreignKeys =
            tables.flatMap { table ->
                rows(
                    driver,
                    "SELECT '$table', \"table\", \"from\", IFNULL(\"to\", ''), on_update, on_delete FROM pragma_foreign_key_list('$table')",
                    6,
                )
            }
        return (master + foreignKeys.map { "fk|$it" }).sorted()
    }

    private fun baselineFile(
        file: SqliteTestFile,
        extraStatements: List<String> = emptyList(),
    ): SqlDriver {
        val driver = SqliteDrivers.openFile(file.path)
        baselineStatements().forEach { driver.execute(null, it, 0) }
        extraStatements.forEach { driver.execute(null, it, 0) }
        driver.execute(null, "PRAGMA user_version = ${InstallationSqliteSchema.BASELINE_VERSION}", 0)
        return driver
    }

    private fun fresh(): List<String> =
        SqliteTestFile().use { file ->
            InstallationSqliteSchema.open(file.path).close()
            val driver = SqliteDrivers.openFile(file.path)
            try {
                describe(driver)
            } finally {
                driver.close()
            }
        }

    @Test
    fun `the frozen v142 baseline plus all steps equals a fresh create`() {
        val upgraded =
            SqliteTestFile().use { file ->
                val driver = baselineFile(file)
                val migrationDriver = SqliteDrivers.openFile(file.path, foreignKeys = false)
                try {
                    assertEquals(InstallationSqliteSchema.BASELINE_VERSION.toLong(), scalar(driver, "PRAGMA user_version"))
                    SqliteMigrationChain.migrate(
                        migrationDriver,
                        InstallationSqliteSchema.BASELINE_VERSION,
                        DatabaseSchemaVersion.CURRENT,
                        SqliteMigrationResources.load(),
                    )
                    assertEquals(DatabaseSchemaVersion.CURRENT.toLong(), scalar(driver, "PRAGMA user_version"))
                    describe(driver)
                } finally {
                    migrationDriver.close()
                    driver.close()
                }
            }
        assertEquals(fresh(), upgraded)
    }

    @Test
    fun `the harness detects a missing step`() {
        val upgraded =
            SqliteTestFile().use { file ->
                val driver = baselineFile(file)
                val migrationDriver = SqliteDrivers.openFile(file.path, foreignKeys = false)
                try {
                    val next = InstallationSqliteSchema.BASELINE_VERSION + 1
                    SqliteMigrationChain.migrate(
                        migrationDriver,
                        InstallationSqliteSchema.BASELINE_VERSION,
                        next,
                        listOf(SqliteMigrationStep(next, "synthetic", listOf("ALTER TABLE shop_info ADD COLUMN synthetic_probe TEXT"))),
                    )
                    describe(driver)
                } finally {
                    migrationDriver.close()
                    driver.close()
                }
            }
        assertNotEquals(fresh(), upgraded)
    }
}
