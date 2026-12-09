package org.example.project.features.backup.data.service

import app.cash.sqldelight.db.QueryResult
import app.cash.sqldelight.db.SqlDriver
import kotlinx.datetime.LocalDateTime
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import org.example.project.core.config.RestoredPathPolicy
import org.example.project.core.domain.enums.setting.RestoredPathSetting
import org.example.project.db.EngineKind
import org.example.project.db.adapters.LocalDateTimeTextAdapter
import org.example.project.features.setup.database.tables.ConfigKey
import org.slf4j.LoggerFactory

/**
 * Flags the restored configuration's folder paths that belong to another installation, inside the
 * restore transaction.
 *
 * A backup carries the original shop's absolute paths — the DATEV export folder, the backup folder,
 * the document storage. Restored onto another machine or install, the scheduler would otherwise run
 * the overdue DATEV catch-up straight into the original shop's folder before anyone could look. This
 * step writes the [ConfigKey.RESTORED_PATHS_REVIEW] row that pauses those writers.
 *
 * **Runs in the restore's own transaction**, on either engine, so the restored paths and the pause on them become
 * visible in the same commit — there is no window in which a scheduler tick sees one without the
 * other. It also always replaces the row: a backup taken while a review was pending must not carry
 * that (stale) state onto the new install, and a clean restore must clear an old one.
 *
 * It must not read anything outside [driver]: the restore transaction holds every table locked, so a read on a
 * second pool connection waits on it forever. That is why the row's timestamp is handed in rather than taken from
 * `currentTimeStamp()`, whose shop-timezone lookup reads `shop_info` on its own connection when its cache is cold
 * (a fresh install's setup restore hung there).
 */
object RestoredPathReviewStep {
    private val logger = LoggerFactory.getLogger(RestoredPathReviewStep::class.java)

    /**
     * Records the foreign paths of every shop's restored config and returns them (merged across
     * shops; there is one in practice). Empty in the normal case of a shop restoring its own backup.
     *
     * @param now the review row's `updated_at`, resolved by the caller before the restore transaction opened
     */
    fun apply(
        driver: SqlDriver,
        kind: EngineKind,
        appDataDir: String,
        now: LocalDateTime,
    ): Map<RestoredPathSetting, String> {
        val foreignByShop =
            readPathSettings(driver).mapValues { (_, settings) ->
                RestoredPathPolicy.foreignPaths(RestoredPathPolicy.configuredPaths(settings), appDataDir)
            }
        replaceReviewRows(driver, kind, foreignByShop.filterValues { it.isNotEmpty() }, now)
        val merged = foreignByShop.values.fold(emptyMap<RestoredPathSetting, String>()) { acc, m -> acc + m }
        if (merged.isNotEmpty()) {
            logger.warn(
                "RestoredPathReviewStep: restored paths outside this installation ({}) — file writes " +
                    "to them are paused until reviewed: {}",
                appDataDir,
                merged,
            )
        }
        return merged
    }

    private fun readPathSettings(driver: SqlDriver): Map<Long, Map<String, JsonElement?>> {
        val keys = RestoredPathSetting.entries.map { RestoredPathPolicy.configKeyOf(it).key }.distinct()
        val placeholders = keys.joinToString(", ") { "?" }
        val result = mutableMapOf<Long, MutableMap<String, JsonElement?>>()
        driver.executeQuery(
            null,
            "SELECT shop_id, \"key\", CAST(\"value\" AS TEXT) FROM shop_configuration WHERE \"key\" IN ($placeholders)",
            { c ->
                while (c.next().value) {
                    val parsed = c.getString(2)?.let { runCatching { Json.parseToJsonElement(it) }.getOrNull() }
                    result.getOrPut(c.getLong(0)!!) { mutableMapOf() }[c.getString(1)!!] = parsed
                }
                QueryResult.Unit
            },
            keys.size,
        ) { keys.forEachIndexed { i, key -> bindString(i, key) } }
        return result
    }

    private fun replaceReviewRows(
        driver: SqlDriver,
        kind: EngineKind,
        pendingByShop: Map<Long, Map<RestoredPathSetting, String>>,
        now: LocalDateTime,
    ) {
        val key = ConfigKey.RESTORED_PATHS_REVIEW
        driver.execute(null, "DELETE FROM shop_configuration WHERE \"key\" = ?", 1) { bindString(0, key.key) }
        // Postgres types the JSON and timestamp parameters itself only with stringtype=unspecified, which the live pool lacks.
        val json = if (kind == EngineKind.POSTGRES) "CAST(? AS jsonb)" else "?"
        val timestamp = if (kind == EngineKind.POSTGRES) "CAST(? AS timestamp)" else "?"
        val updatedAt = LocalDateTimeTextAdapter.encode(now)
        pendingByShop.forEach { (shopId, pending) ->
            driver.execute(
                null,
                "INSERT INTO shop_configuration (shop_id, \"key\", \"value\", description, updated_at) VALUES (?, ?, $json, ?, $timestamp)",
                5,
            ) {
                bindLong(0, shopId)
                bindString(1, key.key)
                bindString(2, Json.encodeToString(JsonObject.serializer(), RestoredPathPolicy.encodeReview(pending)))
                bindString(3, key.description)
                bindString(4, updatedAt)
            }
        }
    }
}
