package org.example.project.database

import app.cash.sqldelight.db.QueryResult
import app.cash.sqldelight.db.SqlDriver
import kotlinx.coroutines.runBlocking
import org.example.project.db.archive.ArchiveRefusal
import org.example.project.db.archive.RestoreSteps
import org.example.project.db.sqlite.SqliteBackupEngine
import org.example.project.db.sqlite.SqliteEngine
import org.example.project.db.testing.SqliteTestFile
import org.example.project.features.backup.data.service.ArchiveCatalogResource
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

class SqliteBackupEngineTest {
    private lateinit var fileA: SqliteTestFile
    private lateinit var fileB: SqliteTestFile
    private lateinit var a: SqliteEngine
    private lateinit var b: SqliteEngine

    @BeforeEach
    fun open() {
        fileA = SqliteTestFile()
        fileB = SqliteTestFile()
        a = InstallationSqliteSchema.open(fileA.path)
        b = InstallationSqliteSchema.open(fileB.path)
    }

    @AfterEach
    fun close() {
        a.close()
        b.close()
        fileA.close()
        fileB.close()
    }

    private fun engine(e: SqliteEngine) = SqliteBackupEngine(e, ArchiveCatalogResource.catalog, DatabaseSchemaVersion.CURRENT)

    private fun SqlDriver.exec(sql: String) = execute(null, sql, 0)

    private fun SqlDriver.long(sql: String): Long = executeQuery(null, sql, { c -> QueryResult.Value(if (c.next().value) c.getLong(0) ?: 0L else 0L) }, 0).value

    private fun SqlDriver.text(sql: String): String? =
        executeQuery(null, sql, { c -> QueryResult.Value(if (c.next().value) c.getString(0) else null) }, 0).value

    private fun seed(driver: SqlDriver) {
        driver.exec(
            "INSERT INTO shop_info (shop_id, shop_name, shop_address, shop_city, zip_code, shop_country, shop_phone, create_at) " +
                "VALUES (1, 'Café „Zum Löwen“ 汉字', 'Haupt,straße \"1\"', 'Köln', 50667, 'DE', '', '2026-03-14T09:00:00.500000')",
        )
        driver.exec(
            "INSERT INTO opening_hours (id, day_of_week, open_time, close_time, is_closed, shop_id, created_at) " +
                "VALUES (3, 1, '09:00:00', '22:30:00', 0, 1, '2026-03-14T09:00:00.000000')",
        )
        driver.exec(
            "INSERT INTO product_category (id, name, en_name, description, is_active, sort_position, updated_at) VALUES " +
                "(1, 'Getränke', NULL, 'line1\nline2', 1, '1.00000', '2026-03-14T09:00:00.000001'), " +
                "(7, 'a,b', '', ' lead and trail ', 0, '2.5', '2026-03-14T10:00:00.000000')",
        )
    }

    private fun backup(e: SqliteEngine): InMemoryArchive = InMemoryArchive().also { archive -> archive.manifest = runBlocking { engine(e).write(archive) } }

    @Test
    fun `an archive written from A restores into B and reads back byte-identical`() {
        seed(a.driver)
        val fromA = backup(a)
        runBlocking { engine(b).restore(fromA.source(), RestoreSteps.NONE) }
        val fromB = backup(b)
        assertEquals(fromA.csv, fromB.csv)
        assertEquals(fromA.manifest, fromB.manifest)
        assertEquals(113, fromA.csv.size)
        // Quoted as Postgres quotes: the comma and the empty string are, the surrounding spaces are not.
        val categories = fromA.csv.getValue("product_category")
        assertTrue(categories.contains("\n7,\"a,b\",\"\",, lead and trail ,false,2.50000,2026-03-14T10:00:00.000000,EVERYWHERE\n"), categories)
    }

    @Test
    fun `restore replaces existing rows and the next id follows the archive's maximum`() {
        seed(a.driver)
        val fromA = backup(a)
        repeat(5) { i -> b.driver.exec("INSERT INTO product_category (name, sort_position, updated_at) VALUES ('old$i', '1', '2026-01-01T00:00:00.000000')") }
        runBlocking { engine(b).restore(fromA.source(), RestoreSteps.NONE) }
        assertEquals(2L, b.driver.long("SELECT COUNT(*) FROM product_category"))
        b.driver.exec("INSERT INTO product_category (name, sort_position, updated_at) VALUES ('next', '1', '2026-01-01T00:00:00.000000')")
        assertEquals(8L, b.driver.long("SELECT id FROM product_category WHERE name = 'next'"))
    }

    @Test
    fun `an archive without a manifest is refused and nothing changes`() {
        seed(a.driver)
        val fromA = backup(a)
        assertFailsWith<ArchiveRefusal.NoManifest> { runBlocking { engine(b).restore(fromA.source(manifest = null), RestoreSteps.NONE) } }
        assertEquals(0L, b.driver.long("SELECT COUNT(*) FROM product_category"))
    }

    @Test
    fun `an archive at another schema version is refused`() {
        val fromA = backup(a)
        val older = fromA.manifest!!.copy(schemaVersion = DatabaseSchemaVersion.CURRENT - 1)
        val refusal =
            assertFailsWith<ArchiveRefusal.SchemaVersionMismatch> { runBlocking { engine(b).restore(fromA.source(manifest = older), RestoreSteps.NONE) } }
        assertEquals(
            "the backup is at database version ${DatabaseSchemaVersion.CURRENT - 1}, this installation is at ${DatabaseSchemaVersion.CURRENT}; " +
                "on SQLite only backups of the same version can be restored",
            refusal.message,
        )
    }

    @Test
    fun `a CSV whose rows differ from its manifest is refused as damaged`() {
        seed(a.driver)
        val fromA = backup(a)
        val cut = fromA.csv.toMutableMap()
        cut["product_category"] =
            cut
                .getValue("product_category")
                .lineSequence()
                .filter { !it.startsWith("7,") }
                .joinToString("\n")
        b.driver.exec("INSERT INTO product_category (name, sort_position, updated_at) VALUES ('keep', '1', '2026-01-01T00:00:00.000000')")
        val refusal = assertFailsWith<ArchiveRefusal.Damaged> { runBlocking { engine(b).restore(fromA.source(csv = cut), RestoreSteps.NONE) } }
        assertEquals("product_category", refusal.table)
        assertEquals(1L, b.driver.long("SELECT COUNT(*) FROM product_category"))
    }

    @Test
    fun `a foreign-key violation rolls back and keeps the previous rows and sequence`() {
        seed(a.driver)
        val clean = backup(a)
        // Re-point the opening hours at a shop the archive does not carry; the manifest still fits the CSV.
        val orphaned =
            clean.csv.mapValues { (table, csv) ->
                if (table ==
                    "opening_hours"
                ) {
                    csv.replace(",1,2026-03-14T09:00:00.000000", ",99,2026-03-14T09:00:00.000000")
                } else {
                    csv
                }
            }
        check(orphaned != clean.csv) { "the opening_hours row was not re-pointed" }
        val fromA =
            InMemoryArchive().also {
                it.csv.putAll(orphaned)
                it.manifest = clean.manifest
            }
        repeat(3) { b.driver.exec("INSERT INTO product_category (name, sort_position, updated_at) VALUES ('old$it', '1', '2026-01-01T00:00:00.000000')") }
        val seqBefore = b.driver.long("SELECT seq FROM sqlite_sequence WHERE name = 'product_category'")
        val failure = assertFailsWith<IllegalStateException> { runBlocking { engine(b).restore(fromA.source(), RestoreSteps.NONE) } }
        assertTrue(failure.message!!.contains("opening_hours -> shop_info: 1 orphaned row(s)"), failure.message)
        assertEquals(3L, b.driver.long("SELECT COUNT(*) FROM product_category"))
        assertEquals(seqBefore, b.driver.long("SELECT seq FROM sqlite_sequence WHERE name = 'product_category'"))
    }

    @Test
    fun `a CHECK violation on the last row rolls back`() {
        seed(a.driver)
        val fromA = backup(a)
        val bad = fromA.csv.toMutableMap()
        val header = bad.getValue("update_settings").lineSequence().first()
        val columns = header.split(',')
        val row =
            columns.joinToString(",") { col ->
                when (col) {
                    "id" -> "1"
                    "channel" -> "NOT_A_CHANNEL"
                    "api_base_url" -> "x"
                    "auto_apply" -> "false"
                    "updated_at" -> "2026-03-14T08:00:00.000000Z"
                    else -> ""
                }
            }
        bad["update_settings"] = "$header\n$row\n"
        val manifest = fromA.manifest!!.let { m -> m.copy(tables = m.tables + ("update_settings" to m.tables.getValue("update_settings").copy(rows = 1))) }
        b.driver.exec("INSERT INTO product_category (name, sort_position, updated_at) VALUES ('keep', '1', '2026-01-01T00:00:00.000000')")
        assertFailsWith<Exception> { runBlocking { engine(b).restore(fromA.source(manifest = manifest, csv = bad), RestoreSteps.NONE) } }
        assertEquals(1L, b.driver.long("SELECT COUNT(*) FROM product_category"))
    }

    @Test
    fun `Postgres legacy spelling loads in canonical form`() {
        val fromA = backup(a)
        val legacy = fromA.csv.toMutableMap()
        val header = legacy.getValue("update_settings").lineSequence().first()
        val row =
            header.split(',').joinToString(",") { col ->
                when (col) {
                    "id" -> "1"
                    "channel" -> "PUBLIC"
                    "api_base_url" -> "https://api.github.com"
                    "auto_apply" -> "t"
                    "last_checked_at" -> "2026-03-14 09:00:00.5+01"
                    "updated_at" -> "2026-03-14 08:00:00+00"
                    else -> ""
                }
            }
        legacy["update_settings"] = "$header\n$row\n"
        val manifest = fromA.manifest!!.let { m -> m.copy(tables = m.tables + ("update_settings" to m.tables.getValue("update_settings").copy(rows = 1))) }
        runBlocking { engine(b).restore(fromA.source(manifest = manifest, csv = legacy), RestoreSteps.NONE) }
        assertEquals(1L, b.driver.long("SELECT auto_apply FROM update_settings"))
        assertEquals("2026-03-14T08:00:00.500000Z", b.driver.text("SELECT last_checked_at FROM update_settings"))
        assertEquals("2026-03-14T08:00:00.000000Z", b.driver.text("SELECT updated_at FROM update_settings"))
    }

    @Test
    fun `restore steps run inside the transaction`() {
        seed(a.driver)
        val fromA = backup(a)
        b.driver.exec("INSERT INTO product_category (name, sort_position, updated_at) VALUES ('keep', '1', '2026-01-01T00:00:00.000000')")
        var sawRows = -1L
        assertFailsWith<IllegalStateException> {
            runBlocking {
                engine(b).restore(
                    fromA.source(),
                    RestoreSteps { driver, _ ->
                        sawRows = driver.long("SELECT COUNT(*) FROM product_category")
                        error("step failed")
                    },
                )
            }
        }
        assertEquals(2L, sawRows)
        assertEquals(1L, b.driver.long("SELECT COUNT(*) FROM product_category"))
    }
}
