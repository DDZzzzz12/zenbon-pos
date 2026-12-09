package org.example.project.database

import app.cash.sqldelight.db.QueryResult
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import org.example.project.core.config.IShopConfigurationManager
import org.example.project.core.config.ShopConfigurationManager
import org.example.project.core.domain.dto.backup.BackupRestoreDto
import org.example.project.core.domain.enums.setting.RestoredPathSetting
import org.example.project.db.sqlite.SqliteBackupEngine
import org.example.project.db.sqlite.SqliteEngine
import org.example.project.db.testing.SqliteTestFile
import org.example.project.features.backup.data.service.ArchiveCatalogResource
import org.example.project.features.backup.data.service.BackupRestoreServiceImpl
import org.example.project.features.setup.data.repository.ConfigurationRepositoryImpl
import org.example.project.features.setup.database.tables.ConfigKey
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File
import java.time.Instant
import kotlin.test.assertFalse
import kotlin.test.assertNotNull

/**
 * QA rt74 N1 (2026-11-27): a backup made through `create-to-server` (API, back office) and `create` stored `lastBackupAt`
 * as server-local time without a zone, while the BACKUP job stores a UTC instant (`BackupJobExecutor`). The back office
 * converts an instant to the viewer's time but shows a zoneless value as it is, so on a server running in UTC it showed
 * the backup two hours before its own copy. Every writer must store an instant.
 */
class LastBackupAtIsAnInstantTest {
    @TempDir
    lateinit var appData: File

    @TempDir
    lateinit var backupFolder: File

    private lateinit var file: SqliteTestFile
    private lateinit var engine: SqliteEngine

    @BeforeEach
    fun open() {
        file = SqliteTestFile()
        engine = InstallationSqliteSchema.open(file.path)
        engine.driver.execute(
            null,
            "INSERT INTO shop_info (shop_id, shop_name, shop_address, shop_city, zip_code, shop_country, shop_phone, create_at) " +
                "VALUES (1, 'S', 'A', 'C', 1, 'DE', '', '2026-01-01T00:00:00.000000')",
            0,
        )
        engine.driver.execute(
            null,
            "INSERT INTO shop_configuration (shop_id, \"key\", \"value\", description) VALUES (1, '${ConfigKey.BACKUP_CONFIG.key}', ?, 'test')",
            1,
        ) { bindString(0, ConfigKey.BACKUP_CONFIG.defaultValue) }
    }

    @AfterEach
    fun close() {
        engine.close()
        file.close()
    }

    private val configManager =
        object : IShopConfigurationManager by ShopConfigurationManager {
            override suspend fun getDocumentStoragePath(): String = File(appData, "documents").absolutePath

            override suspend fun getDefaultBackupPath(): String = backupFolder.absolutePath

            override suspend fun refreshConfiguration(): Boolean = true

            override suspend fun getRestoredPathsPendingReview(): Map<RestoredPathSetting, String> = emptyMap()
        }

    private fun service() =
        BackupRestoreServiceImpl(
            ConfigurationRepositoryImpl(engine),
            engine.transactor,
            configManager,
            SqliteBackupEngine(engine, ArchiveCatalogResource.catalog, DatabaseSchemaVersion.CURRENT),
            { appData.absolutePath },
            postRestoreHooks = emptyList(),
        ) { error("the seeder is not used by a backup") }

    private fun storedLastBackupAt(): String? {
        val text =
            engine.driver
                .executeQuery(
                    null,
                    "SELECT \"value\" FROM shop_configuration WHERE shop_id = 1 AND \"key\" = '${ConfigKey.BACKUP_CONFIG.key}'",
                    { c -> QueryResult.Value(if (c.next().value) c.getString(0) else null) },
                    0,
                ).value ?: return null
        val json = Json.parseToJsonElement(text) as? JsonObject ?: return null
        return (json["lastBackupAt"] as? JsonPrimitive)?.contentOrNull
    }

    private fun assertStoredInstantNotBefore(before: Instant) {
        val stored = storedLastBackupAt()
        val instant = runCatching { Instant.parse(stored) }.getOrNull()
        assertNotNull(instant, "lastBackupAt must be an ISO-8601 instant with a zone, was '$stored'")
        assertFalse(instant.isBefore(before.minusSeconds(1)), "lastBackupAt $instant is before the backup started ($before)")
    }

    @Test
    fun `a backup to the server stores lastBackupAt as an instant`() {
        val before = Instant.now()

        runBlocking { service().createBackupToServer(BackupRestoreDto.CreateBackupToServerRequestDto()) }

        assertStoredInstantNotBefore(before)
    }

    @Test
    fun `a downloaded backup stores lastBackupAt as an instant`() {
        val before = Instant.now()

        runBlocking { service().createBackup(null) }

        assertStoredInstantNotBefore(before)
    }
}
