package org.example.project.database

import kotlinx.coroutines.runBlocking
import org.example.project.core.config.IShopConfigurationManager
import org.example.project.core.config.ShopConfigurationManager
import org.example.project.core.domain.enums.setting.RestoredPathSetting
import org.example.project.features.backup.data.service.BackupRestoreServiceImpl
import org.example.project.features.backup.data.service.PostgresBackupEngine
import org.example.project.infrastructure.plugins.initDB
import org.example.project.testutils.PostgresTestDatabase
import org.example.project.testutils.testConfigurationRepository
import org.example.project.testutils.testTransactor
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import org.koin.core.context.stopKoin
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.file.Files
import java.util.UUID
import java.util.zip.ZipEntry
import java.util.zip.ZipInputStream
import java.util.zip.ZipOutputStream
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * A restore loads a backup older than this build straight into the current schema, so the data steps of the
 * migrations in between never run on its rows (gap analysis 2026-11-20). For a v1.1.1 backup
 * (`flywayVersion` 92, no manifest; it predates V94, V95, V130, V131, V132 and V140) the restore must leave, without a restart: no product linked to a deleted
 * choice group (V94), no cancelled original in "Zu prüfen" (V132), no failed Nachsignierung that still reads as pending (V140), CASHIER without `DOCUMENT_READ` (V130),
 * ADMIN with both issue-report capabilities (V95) and every release marker of this build (V134+).
 */
@Tag("postgres")
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
@DisplayName("Restoring an older backup replays the migration data steps it skipped — real PostgreSQL")
class RestoreSkippedDataStepsPostgresTest {
    private lateinit var pg: PostgresTestDatabase
    private val appData: File = Files.createTempDirectory("skipped-steps").toFile()

    private val configManager =
        object : IShopConfigurationManager by ShopConfigurationManager {
            override suspend fun getDocumentStoragePath(): String = File(appData, "documents").absolutePath

            override suspend fun getDefaultBackupPath(): String? = File(appData, "backups").absolutePath

            override suspend fun refreshConfiguration(): Boolean = true

            override suspend fun getRestoredPathsPendingReview(): Map<RestoredPathSetting, String> = emptyMap()
        }

    private val service by lazy {
        BackupRestoreServiceImpl(
            testConfigurationRepository(),
            testTransactor(),
            configManager,
            PostgresBackupEngine(LiveDataSourceProvider { DatabaseFactory.getDataSource() }),
            { appData.absolutePath },
            postRestoreHooks = listOf(BootReconcilePostRestoreHook { DatabaseFactory.engine() }),
        ) { error("the seeder is not used by the restore") }
    }

    @BeforeAll
    fun start() {
        pg = PostgresTestDatabase.start()
        stopKoin()
        initDB(pg.hikariConfig(), runMigrations = true)
    }

    @AfterAll
    fun stop() {
        if (::pg.isInitialized) {
            DatabaseFactory.close()
            pg.close()
        }
        appData.deleteRecursively()
    }

    private fun exec(sql: String) =
        DatabaseFactory.getDataSource().connection.use { c ->
            // The pool hands out autoCommit=false connections (application.yaml); commit each seed statement.
            c.autoCommit = true
            c.createStatement().use { it.execute(sql) }
        }

    private fun long(sql: String): Long =
        DatabaseFactory.getDataSource().connection.use { c ->
            c.autoCommit = true // also runs the INSERT ... RETURNING seeds, which must commit
            c.createStatement().use { st ->
                st.executeQuery(sql).use { rs ->
                    rs.next()
                    rs.getLong(1)
                }
            }
        }

    /** The state a v1.1.x install had: the rows each skipped migration would have changed. */
    @BeforeEach
    fun seedPreMigrationState() {
        exec("DELETE FROM product_choice_group")
        exec("DELETE FROM invoice")
        val category = long("INSERT INTO product_category (name, sort_position, updated_at) VALUES ('Speisen-${UUID.randomUUID()}', 1, now()) RETURNING id")
        val product =
            long(
                "INSERT INTO product (product_number, name, price, category_id, product_type, updated_at) " +
                    "VALUES ('P-${UUID.randomUUID().toString().take(8)}', 'Test Product', 9.99, $category, 'FOOD', now()) RETURNING id",
            )
        exec(
            "INSERT INTO choice_group (id, name, is_active, updated_at) VALUES (9001, 'Gelöscht', false, now()) ON CONFLICT (id) DO UPDATE SET is_active = false",
        )
        exec("INSERT INTO product_choice_group (product_id, group_id, updated_at) VALUES ($product, 9001, now())")

        val employee = UUID.randomUUID()
        exec(
            "INSERT INTO employees (employee_id, username, password_hash, employee_number, role, created_at, updated_at) " +
                "VALUES ('$employee', 'm${System.nanoTime()}', 'x', 'M-${UUID.randomUUID().toString().take(6)}', 'MANAGER', now(), now())",
        )
        val document =
            long(
                "INSERT INTO documents (filename, file_type, file_path, file_size, uploaded_at, uploaded_by, content_hash) " +
                    "VALUES ('r.pdf', 'INVOICE', 'invoices/r-${UUID.randomUUID()}.pdf', 1, now(), '$employee', '${UUID.randomUUID()}') RETURNING id",
            )
        exec("INSERT INTO invoice (id, source_document_id, extraction_source, invoice_number, created_at) VALUES (8001, $document, 'MANUAL', 'RE-1', now())")
        exec(
            "INSERT INTO invoice (id, source_document_id, extraction_source, invoice_number, preceding_invoice_reference, created_at, reviewed_at) " +
                "VALUES (8002, $document, 'STORNO', 'ST-1', 'RE-1', now(), now())",
        )

        exec(
            "INSERT INTO permission_group_capability (group_id, capability) SELECT id, 'DOCUMENT_READ' FROM permission_group " +
                "WHERE code = 'CASHIER' ON CONFLICT DO NOTHING",
        )
        exec(
            "DELETE FROM permission_group_capability WHERE capability IN ('ISSUE_REPORT_CREATE', 'ISSUE_REPORT_MANAGE') " +
                "AND group_id IN (SELECT id FROM permission_group WHERE code = 'ADMIN')",
        )
        exec("DELETE FROM changelog_release WHERE release_version LIKE '1.2.%'")

        exec("DELETE FROM tse_late_signing")
        exec("DELETE FROM tse_signing_queue")
        exec(
            "INSERT INTO tse_signing_queue (reference_id, entity_type, process_type, process_data, client_id, signing_status, retry_count, " +
                "max_retries, last_error, created_at, last_attempt_at, priority) VALUES ('77', 'BILL', 'Kassenbeleg-V1', 'Beleg^0.00_0.00_0.00_0.00_0.00^', " +
                "'C1', 'FAILED', 1, 1, 'TSE_CONNECTION_FAILED', TIMESTAMP '2026-03-05 16:00:00', TIMESTAMP '2026-03-05 17:00:00', 0)",
        )
        exec(
            "INSERT INTO tse_late_signing (entity_type, reference_id, queued_at, reason_code, reason_text) " +
                "VALUES ('BILL', '77', TIMESTAMP '2026-03-05 16:00:00', 'TSE_UNAVAILABLE', 'TSE nicht erreichbar')",
        )
    }

    /** The service's own backup, re-labelled as written by a build at [version] with no manifest (as before step 3). */
    private fun backupAt(version: Int?): ByteArray {
        val archive = runBlocking { service.createBackup(null) }
        if (version == null) return archive
        val out = ByteArrayOutputStream()
        ZipInputStream(ByteArrayInputStream(archive)).use { zin ->
            ZipOutputStream(out).use { zout ->
                generateSequence { zin.nextEntry }.forEach { e ->
                    var bytes = zin.readBytes()
                    if (e.name == "metadata.json") {
                        bytes =
                            """{"backupDate":"2026-10-01T00:00:00","flywayVersion":"$version","format":"jdbc-copy-csv","filesIncluded":false}""".toByteArray()
                    }
                    zout.putNextEntry(ZipEntry(e.name))
                    zout.write(bytes)
                    zout.closeEntry()
                }
            }
        }
        return out.toByteArray()
    }

    private fun linksToDeletedGroups() = long("SELECT count(*) FROM product_choice_group WHERE group_id = 9001")

    private fun originalUnreviewed() = long("SELECT count(*) FROM invoice WHERE id = 8001 AND reviewed_at IS NULL")

    private fun cashierHasDocumentRead() =
        long(
            "SELECT count(*) FROM permission_group_capability c JOIN permission_group g ON g.id = c.group_id " +
                "WHERE g.code = 'CASHIER' AND c.capability = 'DOCUMENT_READ'",
        ) > 0

    private fun adminIssueReportCapabilities() =
        long(
            "SELECT count(*) FROM permission_group_capability c JOIN permission_group g ON g.id = c.group_id " +
                "WHERE g.code = 'ADMIN' AND c.capability IN ('ISSUE_REPORT_CREATE', 'ISSUE_REPORT_MANAGE')",
        )

    private fun failedLateSigningOpen() = long("SELECT count(*) FROM tse_late_signing WHERE reference_id = '77' AND failed_at IS NULL")

    @Test
    fun `a v1_1_1 backup comes back with every skipped data step applied, without a restart`() {
        val archive = backupAt(92)
        runBlocking { service.restoreBackup(archive) }

        assertEquals(0, linksToDeletedGroups(), "V94: a product still lists a deleted choice group")
        assertEquals(0, originalUnreviewed(), "V132: the cancelled original is still in Zu prüfen")
        assertEquals(0, failedLateSigningOpen(), "V140: the failed Nachsignierung still reads as pending")
        assertFalse(cashierHasDocumentRead(), "V130: CASHIER still holds DOCUMENT_READ")
        assertEquals(2, adminIssueReportCapabilities(), "V95: ADMIN lacks the issue-report capabilities")
        assertTrue(long("SELECT count(*) FROM changelog_release WHERE release_version LIKE '1.2.%'") > 0, "release markers 1.2.x are missing")
    }

    @Test
    fun `a current backup keeps the rows the gated repairs would change`() {
        val archive = backupAt(null)
        runBlocking { service.restoreBackup(archive) }

        assertEquals(1, linksToDeletedGroups(), "the V94 replay fired on a current backup")
        assertEquals(1, originalUnreviewed(), "the V132 replay fired on a current backup")
        assertEquals(1, failedLateSigningOpen(), "the V140 replay fired on a current backup")
    }
}
