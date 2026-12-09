package org.example.project.database

import app.cash.sqldelight.db.QueryResult
import app.cash.sqldelight.db.SqlDriver
import kotlinx.coroutines.runBlocking
import kotlinx.datetime.LocalDateTime
import org.example.project.core.domain.enums.setting.RestoredPathSetting
import org.example.project.db.EngineKind
import org.example.project.db.testing.SqliteTestFile
import org.example.project.features.backup.data.service.RestoredDocumentPaths
import org.example.project.features.backup.data.service.RestoredPathReviewStep
import org.example.project.features.setup.database.tables.ConfigKey
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

/**
 * The restore's in-transaction steps on SQLite, the engine they were not written for (their Postgres leg is
 * `RestoreForeignPathsTest`, through the service). Each case runs in one write transaction it then rolls back,
 * so the document row needs no employee behind its foreign key.
 */
class SqliteRestoreStepsTest {
    private class Rollback : RuntimeException()

    private fun inRolledBackTransaction(block: (SqlDriver) -> Unit) {
        SqliteTestFile().use { file ->
            InstallationSqliteSchema.open(file.path).use { engine ->
                assertFailsWith<Rollback> {
                    runBlocking {
                        engine.transactor.run(write = true) {
                            engine.driver.execute(null, "PRAGMA defer_foreign_keys = ON", 0)
                            block(engine.driver)
                            throw Rollback()
                        }
                    }
                }
            }
        }
    }

    private fun SqlDriver.exec(sql: String) = execute(null, sql, 0)

    private fun SqlDriver.texts(sql: String): List<String?> =
        executeQuery(null, sql, { c -> QueryResult.Value(buildList { while (c.next().value) add(c.getString(0)) }) }, 0).value

    private fun SqlDriver.shop() =
        exec(
            "INSERT INTO shop_info (shop_id, shop_name, shop_address, shop_city, zip_code, shop_country, shop_phone, create_at) " +
                "VALUES (1, 'S', 'A', 'C', 1, 'DE', '', '2026-01-01T00:00:00.000000')",
        )

    @Test
    fun `a foreign backup path is paused and a stale review row replaced`() =
        inRolledBackTransaction { driver ->
            driver.shop()
            driver.exec(
                "INSERT INTO shop_configuration (shop_id, \"key\", \"value\") VALUES (1, '${ConfigKey.BACKUP_CONFIG.key}', '{\"defaultBackupPath\":\"/other/install/backups\"}')",
            )
            driver.exec(
                "INSERT INTO shop_configuration (shop_id, \"key\", \"value\") VALUES (1, '${ConfigKey.RESTORED_PATHS_REVIEW.key}', '{\"DOCUMENT_STORAGE_PATH\":\"/stale\"}')",
            )

            val pending = RestoredPathReviewStep.apply(driver, EngineKind.SQLITE, "/this/install", LocalDateTime(2026, 3, 14, 9, 30))

            assertEquals(mapOf(RestoredPathSetting.BACKUP_PATH to "/other/install/backups"), pending)
            val review = driver.texts("SELECT \"value\" FROM shop_configuration WHERE \"key\" = '${ConfigKey.RESTORED_PATHS_REVIEW.key}'").single()!!
            assertTrue(review.contains("/other/install/backups") && !review.contains("/stale"), review)
            val updatedAt = driver.texts("SELECT updated_at FROM shop_configuration WHERE \"key\" = '${ConfigKey.RESTORED_PATHS_REVIEW.key}'").single()!!
            assertEquals("2026-03-14T09:30:00.000000", updatedAt, "the row carries the timestamp the caller resolved")
        }

    @Test
    fun `an absolute document path into the backed-up root becomes relative`() =
        inRolledBackTransaction { driver ->
            listOf("/old/root/invoices/a.pdf", "invoices/b.pdf", "/elsewhere/c.pdf").forEachIndexed { i, path ->
                driver.exec(
                    "INSERT INTO documents (id, filename, file_type, file_path, file_size, uploaded_at, uploaded_by, content_hash) " +
                        "VALUES (${i + 1}, 'f$i', 'INVOICE', '$path', 1, '2026-01-01T00:00:00.000000', '00000000-0000-0000-0000-000000000001', 'h$i')",
                )
            }

            assertEquals(1, RestoredDocumentPaths.apply(driver, "/old/root/"))
            assertEquals(listOf("invoices/a.pdf", "invoices/b.pdf", "/elsewhere/c.pdf"), driver.texts("SELECT file_path FROM documents ORDER BY id"))
        }
}
