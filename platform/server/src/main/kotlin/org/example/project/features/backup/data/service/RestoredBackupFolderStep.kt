package org.example.project.features.backup.data.service

import app.cash.sqldelight.db.QueryResult
import app.cash.sqldelight.db.SqlDriver
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import org.example.project.core.config.RestoredPathPolicy
import org.example.project.core.domain.enums.setting.RestoredPathSetting
import org.example.project.db.EngineKind
import org.example.project.features.setup.database.tables.ConfigKey
import org.slf4j.LoggerFactory

/**
 * Keeps a backup folder after the restore, inside the restore transaction (QA rt65 F7).
 *
 * The archive's `BACKUP_CONFIG` replaces this installation's. An archive taken before a backup folder was set
 * carries none, and without one every later restore is refused (its safety backup needs the folder) and the
 * scheduled backup fails, until an operator sets it again. So a restored blank `defaultBackupPath` is replaced by
 * [fallback]: this installation's folder from before the restore, or its default `<appData>/backups`.
 *
 * Only the blank case changes. A folder the archive names stays as it is, so one of another installation is still
 * flagged by [RestoredPathReviewStep]; this step runs after that one, and [fallback] is this installation's own
 * folder, which is never put under review.
 *
 * Like [RestoredPathReviewStep] it reads and writes only through [driver]: the restore transaction holds every table.
 */
object RestoredBackupFolderStep {
    private val logger = LoggerFactory.getLogger(RestoredBackupFolderStep::class.java)
    private val field = RestoredPathPolicy.fieldOf(RestoredPathSetting.BACKUP_PATH)
    private val key = ConfigKey.BACKUP_CONFIG

    /** Sets [fallback] on every restored shop whose backup folder is blank; returns those shops' ids. */
    fun apply(
        driver: SqlDriver,
        kind: EngineKind,
        fallback: String,
    ): Set<Long> {
        val blank = shopsWithoutFolder(driver)
        blank.forEach { (shopId, existing) -> write(driver, kind, shopId, existing, fallback) }
        if (blank.isNotEmpty()) {
            logger.warn("RestoredBackupFolderStep: the backup names no backup folder; keeping {} for shops {}", fallback, blank.keys)
        }
        return blank.keys
    }

    /** Every shop of the restored data whose backup folder is blank, with its restored `BACKUP_CONFIG` (null when it has none or it is not a JSON object). */
    private fun shopsWithoutFolder(driver: SqlDriver): Map<Long, JsonObject?> {
        val configs = mutableMapOf<Long, JsonObject?>()
        driver.executeQuery(
            null,
            "SELECT shop_id, CAST(\"value\" AS TEXT) FROM shop_configuration WHERE \"key\" = ?",
            { c ->
                while (c.next().value) {
                    configs[c.getLong(0)!!] = c.getString(1)?.let { parse(it) as? JsonObject }
                }
                QueryResult.Unit
            },
            1,
        ) { bindString(0, key.key) }
        val shops = mutableSetOf<Long>()
        driver.executeQuery(
            null,
            "SELECT DISTINCT shop_id FROM shop_configuration",
            { c ->
                while (c.next().value) shops += c.getLong(0)!!
                QueryResult.Unit
            },
            0,
        )
        return shops
            .associateWith { configs[it] }
            .filterValues { config -> RestoredPathPolicy.configuredPaths(mapOf(key.key to config))[RestoredPathSetting.BACKUP_PATH] == null }
    }

    private fun write(
        driver: SqlDriver,
        kind: EngineKind,
        shopId: Long,
        existing: JsonObject?,
        fallback: String,
    ) {
        val base = existing ?: parse(key.defaultValue) as JsonObject
        val updated = Json.encodeToString(JsonObject.serializer(), JsonObject(base + (field to JsonPrimitive(fallback))))
        // Postgres types the JSON parameter itself only with stringtype=unspecified, which the live pool lacks.
        val json = if (kind == EngineKind.POSTGRES) "CAST(? AS jsonb)" else "?"
        driver.execute(null, "DELETE FROM shop_configuration WHERE shop_id = ? AND \"key\" = ?", 2) {
            bindLong(0, shopId)
            bindString(1, key.key)
        }
        driver.execute(null, "INSERT INTO shop_configuration (shop_id, \"key\", \"value\", description) VALUES (?, ?, $json, ?)", 4) {
            bindLong(0, shopId)
            bindString(1, key.key)
            bindString(2, updated)
            bindString(3, key.description)
        }
    }

    private fun parse(text: String): JsonElement? = runCatching { Json.parseToJsonElement(text) }.getOrNull()
}
