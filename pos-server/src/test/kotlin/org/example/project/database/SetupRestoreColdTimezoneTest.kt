package org.example.project.database

import kotlinx.coroutines.runBlocking
import kotlinx.datetime.TimeZone
import org.example.project.core.config.IShopConfigurationManager
import org.example.project.core.config.ShopConfigurationManager
import org.example.project.core.config.TimezoneConfig
import org.example.project.core.domain.enums.setting.RestoredPathSetting
import org.example.project.db.Transactor
import org.example.project.features.backup.data.service.BackupRestoreServiceImpl
import org.example.project.features.backup.data.service.PostgresBackupEngine
import org.example.project.features.setup.database.tables.ConfigKey
import org.example.project.features.setup.domain.repository.ShopInfoRepository
import org.example.project.infrastructure.plugins.initDB
import org.example.project.testutils.PostgresTestDatabase
import org.example.project.testutils.testConfigurationRepository
import org.example.project.testutils.testShopInfoRepository
import org.example.project.testutils.testTransactor
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.Assertions.assertTimeoutPreemptively
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import org.junit.jupiter.api.function.ThrowingSupplier
import org.koin.core.context.startKoin
import org.koin.core.context.stopKoin
import org.koin.dsl.module
import java.io.File
import java.nio.file.Files
import java.sql.Connection
import java.time.Duration
import kotlin.test.assertEquals
import kotlin.test.assertNotNull

/**
 * Defect D1 of the S6 upgrade rehearsal: on a fresh install `POST /api/setup/restore-backup` never returned.
 *
 * The restore's own transaction holds every table locked; inside it the restored-path review stamped its row with
 * `currentTimeStamp()`, whose shop-timezone lookup — with the cache cold, as on a fresh install — read `shop_info` on a
 * second pool connection and waited on that lock forever. This drives the real service on real PostgreSQL with
 * [TimezoneConfig] registered, bound to the same pool and its cache cleared, and requires the restore to finish.
 *
 * It also pins that the restored shop's timezone is what the server answers afterwards, not the one the pre-restore
 * install had cached. Synthetic data only; "this installation" is a temp directory.
 */
@Tag("postgres")
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
@DisplayName("A setup restore with a cold timezone cache completes — real PostgreSQL")
class SetupRestoreColdTimezoneTest {
    private lateinit var pg: PostgresTestDatabase
    private val thisInstall: File = Files.createTempDirectory("cold-tz-appdata").toFile()
    private val foreignBackups = "/another/installation/backups"

    private val configManager =
        object : IShopConfigurationManager by ShopConfigurationManager {
            override suspend fun getDocumentStoragePath(): String = File(thisInstall, "documents").absolutePath

            override suspend fun getDefaultBackupPath(): String? = File(thisInstall, "backups").absolutePath

            override suspend fun refreshConfiguration(): Boolean = true
        }

    private val service by lazy {
        BackupRestoreServiceImpl(
            testConfigurationRepository(),
            testTransactor(),
            configManager,
            PostgresBackupEngine(LiveDataSourceProvider { DatabaseFactory.getDataSource() }),
            { thisInstall.absolutePath },
            postRestoreHooks = emptyList(),
        ) {
            error("BuiltInJobsSeeder is never used by the restore path")
        }
    }

    @BeforeAll
    fun start() {
        pg = PostgresTestDatabase.start()
        stopKoin()
        initDB(pg.hikariConfig(), runMigrations = true)
        // What the running server binds: the timezone lookup reads shop_info through the live pool.
        startKoin {
            modules(
                module {
                    single<Transactor> { testTransactor() }
                    single<ShopInfoRepository> { testShopInfoRepository() }
                },
            )
        }
    }

    @AfterAll
    fun stop() {
        TimezoneConfig.clearCache()
        stopKoin()
        if (::pg.isInitialized) {
            DatabaseFactory.close()
            pg.close()
        }
        thisInstall.deleteRecursively()
    }

    @Test
    @DisplayName("the restore finishes, the review row is written, and the restored shop's timezone applies")
    fun coldCacheRestoreCompletes() {
        pg.dataSource.connection.use { conn ->
            seedShop(conn, ARCHIVE_ZONE)
            upsertConfig(conn, ConfigKey.BACKUP_CONFIG.key, """{"defaultBackupPath":"$foreignBackups"}""")
        }
        val archive = File(thisInstall, "setup-restore.zip").apply { writeBytes(runBlocking { service.createBackup(null) }) }
        // The install being restored onto has another zone, so a stale cache would be visible afterwards.
        pg.dataSource.connection.use { conn -> conn.createStatement().use { it.execute("UPDATE shop_info SET shop_timezone = '$LIVE_ZONE'") } }
        TimezoneConfig.clearCache()

        val result =
            assertTimeoutPreemptively(
                Duration.ofSeconds(RESTORE_TIMEOUT_SECONDS),
                ThrowingSupplier { runBlocking { service.restoreBackup(archive) } },
                "the setup restore must finish; a hang means a read on a second connection waits on the restore's locks",
            )

        assertEquals(listOf(RestoredPathSetting.BACKUP_PATH), result.restoredPathsNeedingReview.map { it.setting })
        val updatedAt =
            pg.dataSource.connection.use { conn ->
                conn.prepareStatement("SELECT updated_at FROM shop_configuration WHERE key = ?").use { ps ->
                    ps.setString(1, ConfigKey.RESTORED_PATHS_REVIEW.key)
                    ps.executeQuery().use { rs -> if (rs.next()) rs.getTimestamp(1) else null }
                }
            }
        assertNotNull(updatedAt, "the restored-path review row is committed with a timestamp")
        assertEquals(TimeZone.of(ARCHIVE_ZONE), TimezoneConfig.getApplicationTimeZone(), "the restored shop's timezone applies")
    }

    private fun seedShop(
        conn: Connection,
        zone: String,
    ) {
        val existing = conn.createStatement().use { st -> st.executeQuery("SELECT COUNT(*) FROM shop_info").use { rs -> rs.next() && rs.getLong(1) > 0 } }
        if (!existing) {
            val values = LinkedHashMap<String, String>()
            conn
                .prepareStatement(
                    "SELECT column_name, data_type FROM information_schema.columns WHERE table_schema = 'public' " +
                        "AND table_name = 'shop_info' AND is_nullable = 'NO' AND column_default IS NULL AND is_identity = 'NO'",
                ).use { ps ->
                    ps.executeQuery().use { rs ->
                        while (rs.next()) {
                            val type = rs.getString("data_type")
                            values[rs.getString("column_name")] =
                                when {
                                    type.contains("char") || type == "text" -> "'x'"
                                    type == "boolean" -> "FALSE"
                                    type.startsWith("timestamp") || type == "date" -> "NOW()"
                                    else -> "0"
                                }
                        }
                    }
                }
            conn.createStatement().use {
                it.execute("INSERT INTO shop_info (${values.keys.joinToString(", ") { k -> "\"$k\"" }}) VALUES (${values.values.joinToString(", ")})")
            }
        }
        conn.createStatement().use { it.execute("UPDATE shop_info SET shop_timezone = '$zone'") }
    }

    private fun upsertConfig(
        conn: Connection,
        key: String,
        json: String,
    ) {
        conn
            .prepareStatement(
                "INSERT INTO shop_configuration (shop_id, key, value, updated_at) " +
                    "SELECT MIN(shop_id), ?, CAST(? AS jsonb), now() FROM shop_info " +
                    "ON CONFLICT (shop_id, key) DO UPDATE SET value = EXCLUDED.value",
            ).use { ps ->
                ps.setString(1, key)
                ps.setString(2, json)
                ps.executeUpdate()
            }
    }

    private companion object {
        const val RESTORE_TIMEOUT_SECONDS = 90L

        /** Two zones that are not the build machine's own, so every answer can be told apart. */
        val ARCHIVE_ZONE = if (TimeZone.currentSystemDefault().id == "Pacific/Kiritimati") "Asia/Tokyo" else "Pacific/Kiritimati"
        val LIVE_ZONE = if (TimeZone.currentSystemDefault().id == "America/Lima") "Asia/Kolkata" else "America/Lima"
    }
}
