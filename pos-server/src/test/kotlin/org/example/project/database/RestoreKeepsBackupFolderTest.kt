package org.example.project.database

import app.cash.sqldelight.db.QueryResult
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import org.example.project.core.config.IShopConfigurationManager
import org.example.project.core.config.ShopConfigurationManager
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
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * QA rt65 F7: a restore replaced the backup configuration with the archive's, so an archive taken before the backup
 * folder was set left the installation with none, and the next restore was refused (its safety backup needs that
 * folder). A restored blank folder now keeps this installation's folder, or its default `<appData>/backups`.
 *
 * The config manager here reads the backup folder from the database, as the real one does after its refresh.
 */
class RestoreKeepsBackupFolderTest {
    @TempDir
    lateinit var appData: File

    @TempDir
    lateinit var ownFolder: File

    private lateinit var file: SqliteTestFile
    private lateinit var engine: SqliteEngine

    private val defaultFolder get() = File(appData, "backups")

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
    }

    @AfterEach
    fun close() {
        engine.close()
        file.close()
    }

    private val configManager =
        object : IShopConfigurationManager by ShopConfigurationManager {
            override suspend fun getDocumentStoragePath(): String = File(appData, "documents").absolutePath

            override suspend fun getDefaultBackupPath(): String? = storedBackupPath()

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
        ) { error("the seeder is not used by backup and restore") }

    private fun storedBackupPath(): String? {
        val text =
            engine.driver
                .executeQuery(
                    null,
                    "SELECT \"value\" FROM shop_configuration WHERE shop_id = 1 AND \"key\" = '${ConfigKey.BACKUP_CONFIG.key}'",
                    { c -> QueryResult.Value(if (c.next().value) c.getString(0) else null) },
                    0,
                ).value ?: return null
        val json = Json.parseToJsonElement(text) as? JsonObject ?: return null
        return (json["defaultBackupPath"] as? JsonPrimitive)?.contentOrNull?.takeIf { it.isNotBlank() && it != "null" }
    }

    private fun storeBackupConfig(json: String) {
        engine.driver.execute(null, "DELETE FROM shop_configuration WHERE \"key\" = '${ConfigKey.BACKUP_CONFIG.key}'", 0)
        engine.driver.execute(
            null,
            "INSERT INTO shop_configuration (shop_id, \"key\", \"value\", description) VALUES (1, '${ConfigKey.BACKUP_CONFIG.key}', ?, 'test')",
            1,
        ) { bindString(0, json) }
    }

    private fun storeBackupPath(path: String) = storeBackupConfig("""{"defaultBackupPath":${JsonPrimitive(path)},"lastBackupAt":null}""")

    private fun addCustomer(id: Int) {
        engine.driver.execute(
            null,
            "INSERT INTO customers (customer_id, customer_number, first_name, last_name, created_at, updated_at) " +
                "VALUES ('00000000-0000-0000-0000-00000000000$id', 'K$id', 'A', 'B', '2026-01-01T00:00:00.000000', '2026-01-01T00:00:00.000000')",
            0,
        )
    }

    private fun safetyBackups(folder: File): List<File> = folder.listFiles { f -> f.name.startsWith("pre-restore_") }.orEmpty().toList()

    @Test
    fun `an archive without a backup folder keeps this installation's folder and the next restore still writes its safety backup`() {
        storeBackupConfig(ConfigKey.BACKUP_CONFIG.defaultValue)
        val archive = runBlocking { service().createBackup(null) }
        storeBackupPath(ownFolder.absolutePath)
        addCustomer(1)

        assertTrue(runBlocking { service().restoreBackup(archive) }.success)
        assertEquals(ownFolder.absolutePath, storedBackupPath(), "the restore must not leave the installation without a backup folder")

        addCustomer(2)
        assertTrue(runBlocking { service().restoreBackup(archive) }.success, "the second restore must not be refused")
        assertEquals(2, safetyBackups(ownFolder).size, "each restore wrote its own safety backup")
    }

    @Test
    fun `with no folder set on either side the restore falls back to the installation default`() {
        storeBackupConfig(ConfigKey.BACKUP_CONFIG.defaultValue)
        val archive = runBlocking { service().createBackup(null) }

        runBlocking { service().restoreBackup(archive) }
        assertEquals(defaultFolder.absolutePath, storedBackupPath())

        addCustomer(1)
        assertTrue(runBlocking { service().restoreBackup(archive) }.success)
        assertEquals(1, safetyBackups(defaultFolder).size)
    }

    @Test
    fun `a backup folder the archive names is restored unchanged`() {
        val archived = File(appData, "archived-folder").absolutePath
        storeBackupPath(archived)
        val archive = runBlocking { service().createBackup(null) }
        storeBackupPath(ownFolder.absolutePath)

        runBlocking { service().restoreBackup(archive) }
        assertEquals(archived, storedBackupPath())
    }
}
