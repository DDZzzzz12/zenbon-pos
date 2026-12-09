package org.example.project.database

import app.cash.sqldelight.db.QueryResult
import kotlinx.coroutines.runBlocking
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
import org.example.project.infrastructure.errors.PosException
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.util.zip.ZipEntry
import java.util.zip.ZipInputStream
import java.util.zip.ZipOutputStream
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

/** The backup service end to end on a SQLite installation: back up to a folder, restore that file, documents included. */
class SqliteServiceRestoreTest {
    @TempDir
    lateinit var appData: File

    private lateinit var file: SqliteTestFile
    private lateinit var engine: SqliteEngine

    private val documents get() = File(appData, "documents")
    private val backups get() = File(appData, "backups")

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
            override suspend fun getDocumentStoragePath(): String = documents.absolutePath

            override suspend fun getDefaultBackupPath(): String? = backups.absolutePath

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

    private fun count(sql: String): Long =
        engine.driver.executeQuery(null, sql, { c -> QueryResult.Value(if (c.next().value) c.getLong(0)!! else 0L) }, 0).value

    @Test
    fun `a backup to the server folder restores, documents included`() {
        File(documents, "invoices/Rechnung-März.pdf").apply { parentFile.mkdirs() }.writeText("%PDF")
        engine.driver.execute(
            null,
            "INSERT INTO product_category (id, name, sort_position, updated_at) VALUES (5, 'Getränke', '1', '2026-01-01T00:00:00.000000')",
            0,
        )
        val saved = runBlocking { service().createBackupToServer(BackupRestoreDto.CreateBackupToServerRequestDto(savePath = backups.absolutePath)) }

        engine.driver.execute(
            null,
            "INSERT INTO product_category (id, name, sort_position, updated_at) VALUES (6, 'later', '1', '2026-01-01T00:00:00.000000')",
            0,
        )
        documents.deleteRecursively()
        val result = runBlocking { service().restoreFromServerFile(saved.filePath) }

        assertTrue(result.success)
        assertEquals(1L, count("SELECT COUNT(*) FROM product_category WHERE id IN (5, 6)"))
        assertEquals("%PDF", File(documents, "invoices/Rechnung-März.pdf").readText())
    }

    private fun safetyBackups(): List<File> = backups.listFiles { f -> f.name.startsWith("pre-restore_") }.orEmpty().toList()

    @Test
    fun `no business data means no pre-restore safety backup`() {
        val saved = runBlocking { service().createBackupToServer(BackupRestoreDto.CreateBackupToServerRequestDto(savePath = backups.absolutePath)) }
        runBlocking { service().restoreFromServerFile(saved.filePath) }
        assertTrue(safetyBackups().isEmpty(), "an empty database needs no safety backup")
    }

    @Test
    fun `a customer row without any order still gets a pre-restore safety backup`() {
        val saved = runBlocking { service().createBackupToServer(BackupRestoreDto.CreateBackupToServerRequestDto(savePath = backups.absolutePath)) }
        engine.driver.execute(
            null,
            "INSERT INTO customers (customer_id, customer_number, first_name, last_name, created_at, updated_at) " +
                "VALUES ('00000000-0000-0000-0000-000000000001', 'K1', 'A', 'B', '2026-01-01T00:00:00.000000', '2026-01-01T00:00:00.000000')",
            0,
        )
        assertEquals(0L, count("SELECT COUNT(*) FROM t_order"))
        runBlocking { service().restoreFromServerFile(saved.filePath) }
        assertEquals(1, safetyBackups().size, "business data without orders must still be backed up before it is replaced")
    }

    @Test
    fun `a backup at another version is refused with the SQLite wording`() {
        val saved = runBlocking { service().createBackupToServer(BackupRestoreDto.CreateBackupToServerRequestDto(savePath = backups.absolutePath)) }
        val older = File(appData, "older.zip")
        rewriteVersion(File(saved.filePath), older, DatabaseSchemaVersion.CURRENT - 1)
        val refusal = assertFailsWith<PosException> { runBlocking { service().restoreFromServerFile(older.absolutePath) } }
        assertEquals(400, refusal.httpStatus.value)
        assertTrue(refusal.message!!.contains("on SQLite only backups of the same version can be restored"), refusal.message)
    }

    private fun addCustomer() {
        engine.driver.execute(
            null,
            "INSERT INTO customers (customer_id, customer_number, first_name, last_name, created_at, updated_at) " +
                "VALUES ('00000000-0000-0000-0000-000000000001', 'K1', 'A', 'B', '2026-01-01T00:00:00.000000', '2026-01-01T00:00:00.000000')",
            0,
        )
    }

    @Test
    fun `a refused restore writes no safety backup`() {
        val saved = runBlocking { service().createBackupToServer(BackupRestoreDto.CreateBackupToServerRequestDto(savePath = backups.absolutePath)) }
        val other = File(appData, "other.zip")
        rewriteVersion(File(saved.filePath), other, DatabaseSchemaVersion.CURRENT + 1)
        addCustomer()

        assertFailsWith<PosException> { runBlocking { service().restoreFromServerFile(other.absolutePath) } }
        assertTrue(safetyBackups().isEmpty(), "a refused restore changes nothing, so it must not write a safety backup")
        assertEquals(1L, count("SELECT COUNT(*) FROM customers"))
    }

    @Test
    fun `a safety backup never overwrites an existing archive of the same second`() {
        val saved = runBlocking { service().createBackupToServer(BackupRestoreDto.CreateBackupToServerRequestDto(savePath = backups.absolutePath)) }
        addCustomer()
        // Occupy the names of the next few seconds, so the restore below collides whatever second it starts in.
        val now = java.time.LocalDateTime.now()
        val format =
            java.time.format.DateTimeFormatter
                .ofPattern("yyyyMMdd_HHmmss")
        val occupied = (0L..3L).map { File(backups, "pre-restore_${now.plusSeconds(it).format(format)}.zip").apply { writeText("earlier") } }

        runBlocking { service().restoreFromServerFile(saved.filePath) }

        assertTrue(occupied.all { it.readText() == "earlier" }, "an existing pre-restore archive was overwritten")
        assertEquals(occupied.size + 1, safetyBackups().size)
    }

    /** Copies [from] to [to] with the manifest's schema version set to [version]. */
    private fun rewriteVersion(
        from: File,
        to: File,
        version: Int,
    ) {
        ZipInputStream(FileInputStream(from)).use { zin ->
            ZipOutputStream(FileOutputStream(to)).use { zout ->
                generateSequence { zin.nextEntry }.forEach { e ->
                    var bytes = zin.readBytes()
                    if (e.name == "metadata.json") {
                        bytes = bytes.decodeToString().replace("\"schemaVersion\":${DatabaseSchemaVersion.CURRENT}", "\"schemaVersion\":$version").toByteArray()
                    }
                    zout.putNextEntry(ZipEntry(e.name))
                    zout.write(bytes)
                    zout.closeEntry()
                }
            }
        }
    }
}
