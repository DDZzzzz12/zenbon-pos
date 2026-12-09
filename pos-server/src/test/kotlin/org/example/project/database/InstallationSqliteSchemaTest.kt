package org.example.project.database

import app.cash.sqldelight.db.QueryResult
import app.cash.sqldelight.db.SqlSchema
import app.cash.sqldelight.driver.jdbc.sqlite.JdbcSqliteDriver
import org.example.project.accounting.db.AccountingDatabase
import org.example.project.accounting.db.AccountingSqliteStubs
import org.example.project.backoffice.db.BackofficeDatabase
import org.example.project.backoffice.db.BackofficeSqliteStubs
import org.example.project.db.testing.SchemaSnapshot
import org.example.project.db.testing.SqliteTestFile
import org.example.project.ecr.db.EcrDatabase
import org.example.project.ecr.db.EcrSqliteStubs
import org.example.project.fiscal.db.FiscalDatabase
import org.example.project.fiscal.db.FiscalSqliteStubs
import org.example.project.platform.db.PlatformDatabase
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

class InstallationSqliteSchemaTest {
    private fun freshInstallTables(): Set<String> =
        requireNotNull(javaClass.classLoader.getResource("fresh-install-schema.pg.snapshot.txt")) { "snapshot missing" }
            .readText()
            .lineSequence()
            .filter { it.startsWith("column ") }
            .map { it.removePrefix("column ").substringBefore('.') }
            .toSet() - "flyway_schema_history"

    private fun <T> withInstallation(block: (JdbcSqliteDriver) -> T): T =
        SqliteTestFile().use { file ->
            InstallationSqliteSchema.open(file.path).close()
            val driver = JdbcSqliteDriver("jdbc:sqlite:${file.path}")
            try {
                block(driver)
            } finally {
                driver.close()
            }
        }

    private fun JdbcSqliteDriver.scalar(sql: String): Long =
        executeQuery(null, sql, { c -> QueryResult.Value(if (c.next().value) c.getLong(0) ?: 0L else 0L) }, 0).value

    @Test
    fun `creates every data table of a fresh install exactly once`() {
        withInstallation { driver ->
            val tables = SchemaSnapshot.ofSqlite(driver).map { it.name }
            assertEquals(tables.size, tables.toSet().size, "a table was created twice")
            assertEquals(freshInstallTables(), tables.toSet())
            assertEquals(113, tables.size)
        }
    }

    @Test
    fun `each table carries its owner's columns, not a stub's`() {
        val owned: Map<String, List<String>> =
            buildMap {
                ownerSchemas.forEach { (schema, stubs) ->
                    SqliteTestFile().use { file ->
                        val alone = JdbcSqliteDriver("jdbc:sqlite:${file.path}")
                        try {
                            schema.create(alone)
                            SchemaSnapshot.ofSqlite(alone).filter { it.name !in stubs }.forEach { put(it.name, it.columns.map { c -> c.name }.sorted()) }
                        } finally {
                            alone.close()
                        }
                    }
                }
            }
        withInstallation { driver ->
            val combined = SchemaSnapshot.ofSqlite(driver).associate { it.name to it.columns.map { c -> c.name }.sorted() }
            assertEquals(owned, combined)
            listOf("shop_info", "employees", "bill").forEach { assertTrue(combined.getValue(it).size > 1, "$it is a stub") }
        }
    }

    @Test
    fun `user_version is CURRENT and a file below the baseline is refused`() {
        SqliteTestFile().use { file ->
            InstallationSqliteSchema.open(file.path).close()
            val driver = JdbcSqliteDriver("jdbc:sqlite:${file.path}")
            try {
                assertEquals(DatabaseSchemaVersion.CURRENT.toLong(), driver.scalar("PRAGMA user_version"))
                driver.execute(null, "PRAGMA user_version = ${InstallationSqliteSchema.BASELINE_VERSION - 1}", 0)
            } finally {
                driver.close()
            }
            val refusal = assertFailsWith<IllegalStateException> { InstallationSqliteSchema.open(file.path) }
            assertEquals(
                SqliteRefusalMessage.tooOld(file.path, InstallationSqliteSchema.BASELINE_VERSION - 1, InstallationSqliteSchema.BASELINE_VERSION),
                refusal.message,
            )
        }
    }

    @Test
    fun `every foreign key targets a table and column of the file`() {
        withInstallation { driver ->
            val columns = SchemaSnapshot.ofSqlite(driver).associate { it.name to it.columns.map { c -> c.name }.toSet() }
            val dangling = mutableListOf<String>()
            columns.keys.forEach { table ->
                driver.executeQuery(
                    null,
                    "SELECT \"table\", \"to\", \"from\" FROM pragma_foreign_key_list('$table')",
                    { c ->
                        while (c.next().value) {
                            val target = c.getString(0)!!
                            val to = c.getString(1)
                            val targetColumns = columns[target]
                            if (targetColumns == null || (to != null && to !in targetColumns)) dangling += "$table.${c.getString(2)} -> $target.$to"
                        }
                        QueryResult.Unit
                    },
                    0,
                )
            }
            assertEquals(emptyList<String>(), dangling)
            assertEquals(0L, driver.scalar("SELECT COUNT(*) FROM pragma_foreign_key_check"))
        }
    }

    @Test
    fun `inspect reads the real version of a zero-byte main file whose data is only in the wal`() {
        val source =
            java.nio.file.Files
                .createTempDirectory("walsrc")
                .toFile()
        val target =
            java.nio.file.Files
                .createTempDirectory("waldst")
                .toFile()
        try {
            val db = java.io.File(source, "z.db")
            java.sql.DriverManager.getConnection("jdbc:sqlite:${db.path}").use { c ->
                c.createStatement().use { it.execute("PRAGMA wal_autocheckpoint = 0") }
                c.createStatement().use { it.execute("PRAGMA journal_mode = WAL") }
                c.createStatement().use { it.execute("CREATE TABLE t (a INTEGER)") }
                c.createStatement().use { it.execute("PRAGMA user_version = 142") }
                // Uncheckpointed: the connection is still open, so the data is in z.db-wal.
                val wal = java.io.File(source, "z.db-wal")
                val main = java.io.File(target, "z.db")
                main.createNewFile() // a zero-byte main file
                wal.copyTo(java.io.File(target, "z.db-wal"))
                assertEquals(0L, main.length())
                assertTrue(java.io.File(target, "z.db-wal").length() > 0L)
                val found = InstallationSqliteSchema.inspect(main.path)
                assertEquals(InstallationSqliteSchema.Inspection(142, true), found)
                assertTrue(java.io.File(target, "z.db-wal").length() > 0L, "inspect must not touch the wal")
            }
        } finally {
            source.deleteRecursively()
            target.deleteRecursively()
        }
    }

    @Test
    fun `inspect opens a path with a space, a hash and a percent sign`() {
        val dir =
            java.nio.file.Files
                .createTempDirectory("odd dir #1 %")
                .toFile()
        try {
            val db = java.io.File(dir, "a b#c.db")
            java.sql.DriverManager.getConnection("jdbc:sqlite:${db.path}").use { c ->
                c.createStatement().use {
                    it.execute("CREATE TABLE t (a INTEGER)")
                    it.execute("PRAGMA user_version = 77")
                }
            }
            assertEquals(InstallationSqliteSchema.Inspection(77, true), InstallationSqliteSchema.inspect(db.path))
        } finally {
            dir.deleteRecursively()
        }
    }

    private companion object {
        val ownerSchemas: List<Pair<SqlSchema<QueryResult.Value<Unit>>, Set<String>>> =
            listOf(
                PlatformDatabase.Schema to emptySet(),
                EcrDatabase.Schema to EcrSqliteStubs.TABLES,
                FiscalDatabase.Schema to FiscalSqliteStubs.TABLES,
                AccountingDatabase.Schema to AccountingSqliteStubs.TABLES,
                BackofficeDatabase.Schema to BackofficeSqliteStubs.TABLES,
            )
    }
}
