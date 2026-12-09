package org.example.project.database.engine

import app.cash.sqldelight.db.QueryResult
import kotlinx.coroutines.runBlocking
import org.example.project.core.config.IShopConfigurationManager
import org.example.project.core.config.ShopConfigurationManager
import org.example.project.core.domain.dto.backup.BackupRestoreDto
import org.example.project.core.domain.enums.setting.RestoredPathSetting
import org.example.project.database.DatabaseBootConfig
import org.example.project.database.DatabaseFactory
import org.example.project.database.DatabaseSchemaVersion
import org.example.project.database.LiveDataSourceProvider
import org.example.project.db.EngineKind
import org.example.project.db.sqlite.SqliteEngine
import org.example.project.features.backup.data.service.BackupRestoreServiceImpl
import org.example.project.features.setup.data.repository.ConfigurationRepositoryImpl
import org.example.project.infrastructure.di.engineBackup
import org.example.project.infrastructure.errors.PosException
import org.example.project.infrastructure.plugins.initDB
import org.junit.jupiter.api.AfterEach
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

/** The backup engine is chosen by the database engine (step 4 T4): SQLite gets its own, Postgres keeps its own. */
class BackupEngineBindingTest {
    @TempDir
    lateinit var dir: File

    @AfterEach
    fun closeFactory() = DatabaseFactory.close()

    private val neverCalled = LiveDataSourceProvider { error("the live pool must not be touched on SQLite") }

    private fun bootSqlite(): SqliteEngine {
        initDB(DatabaseBootConfig.Sqlite(File(dir, "demo.db").path))
        return DatabaseFactory.engine() as SqliteEngine
    }

    @Test
    fun sqliteEngineGetsSqliteBackup() {
        assertEquals(EngineKind.SQLITE, engineBackup(bootSqlite(), neverCalled).kind)
    }

    @Test
    fun postgresPathDoesNotTouchPoolOnSqlite() {
        // Construction and kind of the SQLite engine never call the provider (it would throw).
        val engine = engineBackup(bootSqlite(), neverCalled)
        assertEquals(EngineKind.SQLITE, engine.kind)
    }

    @Test
    fun postgresEngineGetsPostgresBackup() {
        // A Postgres engine needs a live server; the factory function only needs the kind, so use a stub of the
        // engine's kind through the SQLite handle's type check: the Postgres branch is exercised by the provider
        // never being called at construction.
        val sqlite = bootSqlite()
        val stub =
            object : org.example.project.db.DatabaseEngine by sqlite {
                override val kind: EngineKind = EngineKind.POSTGRES
            }
        val backup = engineBackup(stub, neverCalled)
        assertEquals(EngineKind.POSTGRES, backup.kind)
    }

    private val configManager
        get() =
            object : IShopConfigurationManager by ShopConfigurationManager {
                override suspend fun getDocumentStoragePath(): String = File(dir, "documents").absolutePath

                override suspend fun getDefaultBackupPath(): String? = File(dir, "backups").absolutePath

                override suspend fun refreshConfiguration(): Boolean = true

                override suspend fun getRestoredPathsPendingReview(): Map<RestoredPathSetting, String> = emptyMap()
            }

    private fun service(engine: SqliteEngine) =
        BackupRestoreServiceImpl(
            ConfigurationRepositoryImpl(engine),
            engine.transactor,
            configManager,
            engineBackup(engine, neverCalled),
            { dir.absolutePath },
            postRestoreHooks = emptyList(),
        ) { error("the seeder is not used by backup and restore") }

    private fun locationTypes(engine: SqliteEngine): Long =
        engine.driver
            .executeQuery(
                null,
                "SELECT COUNT(*) FROM location_types",
                { c -> QueryResult.Value(if (c.next().value) c.getLong(0)!! else 0L) },
                0,
            ).value

    @Test
    fun serviceBackupAndRestoreOnBootedSqlite() {
        val engine = bootSqlite()
        val backups = File(dir, "backups")
        val request = BackupRestoreDto.CreateBackupToServerRequestDto(savePath = backups.absolutePath)
        val saved = runBlocking { service(engine).createBackupToServer(request) }
        val before = locationTypes(engine)
        engine.driver.execute(null, "DELETE FROM location_types WHERE id = 5", 0)
        assertEquals(before - 1, locationTypes(engine))

        val result = runBlocking { service(engine).restoreFromServerFile(saved.filePath) }

        assertTrue(result.success)
        assertEquals(before, locationTypes(engine))

        val older = File(dir, "older.zip")
        rewriteVersion(File(saved.filePath), older, DatabaseSchemaVersion.CURRENT - 1)
        val refusal = assertFailsWith<PosException> { runBlocking { service(engine).restoreFromServerFile(older.absolutePath) } }
        assertEquals(400, refusal.httpStatus.value)
        assertEquals(before, locationTypes(engine))
    }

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
