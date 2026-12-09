package org.example.project.features.fiscalgolden

import com.zaxxer.hikari.HikariDataSource
import org.example.project.core.domain.dto.dsfinvk.DsfinvkExportDto
import org.example.project.database.DatabaseSchemaVersion
import org.example.project.database.InMemoryArchive
import org.example.project.database.InstallationSqliteSchema
import org.example.project.database.LiveDataSourceProvider
import org.example.project.db.archive.ColumnFamily
import org.example.project.db.archive.CsvReader
import org.example.project.db.archive.RestoreSteps
import org.example.project.db.sqlite.SqliteBackupEngine
import org.example.project.db.testing.SqliteTestFile
import org.example.project.features.backup.data.service.ArchiveCatalogResource
import org.example.project.features.backup.data.service.PostgresBackupEngine
import org.example.project.features.backup.data.service.PostgresCanonicalSelect
import org.example.project.features.backup.data.service.RestoreRepairs
import org.example.project.features.dsfinvk.domain.service.DsfinvkExportService
import org.example.project.testutils.TestDbHandle
import org.example.project.testutils.seed.TestSql
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import org.junit.jupiter.api.Timeout
import org.junit.jupiter.api.io.TempDir
import org.koin.core.context.GlobalContext
import org.postgresql.copy.CopyManager
import org.postgresql.core.BaseConnection
import java.io.ByteArrayInputStream
import java.io.File
import java.io.StringWriter
import java.util.concurrent.TimeUnit
import java.util.zip.ZipInputStream
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * Spec §4.6's round trip on the fiscal golden day: Postgres → archive → SQLite → archive → Postgres. The two
 * archives must be byte-identical table by table (one canonical spelling, one row order), and the DSFinV-K package
 * exported after the round trip must equal the one exported before it, file by file after the golden
 * normalisation ([FiscalExportGoldenPostgresTest] pins the "before" against the H2 goldens).
 *
 * The day runs on its `TestDb` database (embedded Postgres, a copy of the fresh-install template); the archive is
 * written from and restored into that database's pool. Its manifest is stamped with this build's version before the
 * SQLite leg, as before (a production archive carries it from `flyway_schema_history`).
 */
@Tag("postgres")
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
@Timeout(value = 600, unit = TimeUnit.SECONDS, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
@DisplayName("Backup round trip Postgres → SQLite → Postgres on the fiscal golden day")
class BackupRoundTripPostgresTest {
    @TempDir
    lateinit var docRoot: File

    /** The scenario's database, set by each case from its result. */
    private lateinit var sql: TestSql

    @Test
    fun `the fiscal day survives Postgres to SQLite to Postgres and exports the same package`() =
        FiscalGoldenScenario(docRoot).app { _, result ->
            sql = result.sql
            val normalizer = GoldenNormalizer(docRoot.absolutePath, result.runDate, result.runStart)
            val service = GlobalContext.get().get<DsfinvkExportService>()
            val request = DsfinvkExportDto.ExportRequestDto(startDate = "2026-03-01", endDate = "2026-03-31", includeTseTar = true)
            seedExtraRows((result.db as TestDbHandle).dataSource)
            val before = packageOf(service.generateExport(request), normalizer)

            val postgres = PostgresBackupEngine(LiveDataSourceProvider { (result.db as TestDbHandle).dataSource as HikariDataSource })
            val p1 = InMemoryArchive().also { it.manifest = postgres.write(it).copy(schemaVersion = DatabaseSchemaVersion.CURRENT) }
            assertFamiliesCovered(p1)

            val s1 =
                SqliteTestFile().use { file ->
                    InstallationSqliteSchema.open(file.path).use { sqliteEngine ->
                        val sqlite = SqliteBackupEngine(sqliteEngine, ArchiveCatalogResource.catalog, DatabaseSchemaVersion.CURRENT)
                        sqlite.restore(p1.source(), RestoreSteps.NONE)
                        InMemoryArchive().also { it.manifest = sqlite.write(it) }
                    }
                }

            val differing = p1.csv.keys.filter { p1.csv[it] != s1.csv[it] }
            assertEquals(emptyList<String>(), differing, "tables whose SQLite archive differs from the Postgres one")
            assertEquals(p1.csv.keys, s1.csv.keys)
            assertEquals(p1.manifest!!.tables, s1.manifest!!.tables)
            assertEquals("SQLITE", s1.manifest!!.engine)

            postgres.restore(s1.source(), RestoreSteps.NONE)
            val after = packageOf(service.generateExport(request), normalizer)
            assertEquals(before.keys, after.keys)
            val changed = before.keys.filter { !before.getValue(it).contentEquals(after.getValue(it)) }
            assertEquals(emptyList<String>(), changed, "DSFinV-K files that changed across the round trip")
        }

    @Test
    fun `restoring a current archive leaves every repair a no-op`() =
        FiscalGoldenScenario(docRoot).app { _, result ->
            sql = result.sql
            val postgres = PostgresBackupEngine(LiveDataSourceProvider { (result.db as TestDbHandle).dataSource as HikariDataSource })
            val archive = InMemoryArchive().also { it.manifest = postgres.write(it) }
            (result.db as TestDbHandle).dataSource.connection.use { conn ->
                conn.autoCommit = false
                try {
                    RestoreRepairs.apply(conn)
                    val copy = CopyManager(conn.unwrap(BaseConnection::class.java))
                    val changed =
                        archive.csv.keys.filter { table ->
                            val now = StringWriter().also { copy.copyOut(PostgresCanonicalSelect.copyOut(conn, table), it) }.toString()
                            now != archive.csv.getValue(table)
                        }
                    assertEquals(emptyList<String>(), changed, "tables RestoreRepairs changed on a current archive")
                } finally {
                    conn.rollback()
                }
            }
        }

    /** Rows the fiscal day does not write: non-ASCII and CSV-syntax text, and the families it leaves empty (timestamptz, time, real). */
    private fun seedExtraRows(dataSource: javax.sql.DataSource) =
        dataSource.connection.use { conn ->
            // Commit each seed statement, whatever the pool's autoCommit default is.
            conn.autoCommit = true
            conn.createStatement().use {
                it.execute(
                    "INSERT INTO product_category (name, en_name, description, is_active, sort_position, updated_at, visibility) " +
                        "VALUES ('Getränke € 汉字', '\"quoted\", comma', E'two\\nlines', true, 9.5, now(), 'EVERYWHERE')",
                )
                it.execute(
                    "UPDATE update_settings SET last_checked_at = '2026-03-14 09:00:00.5+01', token_set_at = NULL, updated_at = '2026-03-14 08:00:00+00'",
                )
                it.execute(
                    "INSERT INTO update_settings (id, channel, api_base_url, auto_apply, last_checked_at, updated_at) " +
                        "SELECT 1, 'PUBLIC', 'https://api.github.com', false, '2026-03-14 09:00:00.5+01', '2026-03-14 08:00:00+00' " +
                        "WHERE NOT EXISTS (SELECT 1 FROM update_settings)",
                )
                it.execute(
                    "INSERT INTO opening_hours (day_of_week, open_time, close_time, is_closed, shop_id, created_at) " +
                        "SELECT 1, '09:00', '22:30', false, MIN(shop_id), now() FROM shop_info",
                )
                it.execute(
                    "INSERT INTO room_element (element_type, height, location_type_id, position_x, position_y, rotation, width, created_at, updated_at) " +
                        "VALUES ('WALL', 100, 1, 1.5, 0.000015, 0, 12.3, now(), now())",
                )
            }
        }

    /** Every family the archive spells must actually occur, or the byte comparison proves nothing about it. */
    private fun assertFamiliesCovered(archive: InMemoryArchive) {
        val wanted =
            setOf(
                ColumnFamily.TIMESTAMP,
                ColumnFamily.TIMESTAMPTZ,
                ColumnFamily.BOOLEAN,
                ColumnFamily.DECIMAL,
                ColumnFamily.JSON,
                ColumnFamily.UUID,
                ColumnFamily.DATE,
                ColumnFamily.TIME,
                ColumnFamily.REAL,
                ColumnFamily.INTEGER,
                ColumnFamily.TEXT,
            )
        val seen = mutableSetOf<ColumnFamily>()
        archive.csv.forEach { (table, csv) ->
            val shape = ArchiveCatalogResource.catalog.table(table) ?: return@forEach
            val reader = CsvReader(csv.iterator())
            if (!reader.hasNext()) return@forEach
            val header = reader.next()
            reader.forEach { row -> row.forEachIndexed { i, v -> if (v != null) shape.column(header[i]!!)?.let { seen += it.family } } }
        }
        assertTrue(seen.containsAll(wanted), "families with no value in the scenario archive: ${wanted - seen}")
    }

    private fun packageOf(
        zip: ByteArray,
        normalizer: GoldenNormalizer,
    ): Map<String, ByteArray> =
        ZipInputStream(ByteArrayInputStream(zip)).use { z ->
            generateSequence { z.nextEntry }
                .filterNot { it.isDirectory }
                .map { e -> e.name to z.readBytes().let { if (e.name.endsWith(".tar")) it else normalizer.normalizeBytes(it) } }
                .toList()
                .toMap()
        }
}
