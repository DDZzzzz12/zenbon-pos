package org.example.project.features.setup.data.repository

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import org.example.project.core.locks.PlatformLocks
import org.example.project.db.DatabaseEngine
import org.example.project.features.setup.database.tables.ConfigKey
import org.example.project.features.setup.domain.repository.ConfigurationContributor
import org.example.project.platform.db.PlatformDatabases
import org.example.project.utils.formatter.currentTimeStamp
import org.slf4j.LoggerFactory

/**
 * [ConfigurationRepository] on any [DatabaseEngine] (SQLite or PostgreSQL). Never opens a transaction.
 *
 * The upsert has no `ON CONFLICT`: it updates, and when that touched no row takes
 * [PlatformLocks.CONFIG_ROW_INSERT], updates again (a concurrent inserter may have committed meanwhile)
 * and inserts only if the row is still missing.
 */
class ConfigurationRepositoryImpl(
    private val engine: DatabaseEngine,
    private val contributors: List<ConfigurationContributor> = emptyList(),
) : ConfigurationRepository {
    private val logger = LoggerFactory.getLogger(ConfigurationRepositoryImpl::class.java)
    private val queries = PlatformDatabases.create(engine.driver).shopConfigurationQueries

    override fun getSetting(
        shopId: Long,
        key: String,
    ): JsonElement? = queries.selectValue(shopId, key).executeAsOneOrNull()

    override fun getSettingAsString(
        shopId: Long,
        key: String,
    ): String? = getSetting(shopId, key)?.let(::asString)

    override fun getStringSetting(
        shopId: Long,
        configKey: ConfigKey,
    ): String = getSetting(shopId, configKey.key)?.let(::asString) ?: configKey.defaultValue

    override fun getJsonObjectSetting(
        shopId: Long,
        configKey: ConfigKey,
    ): JsonObject? = getSetting(shopId, configKey.key) as? JsonObject

    override fun getJsonArraySetting(
        shopId: Long,
        configKey: ConfigKey,
    ): JsonArray? = getSetting(shopId, configKey.key) as? JsonArray

    override fun setSetting(
        shopId: Long,
        configKey: ConfigKey,
        value: Any,
        description: String?,
    ) {
        val jsonElement = valueToJsonElement(value)

        contributors.forEach { it.onSettingWritten(configKey, value.toString()) }

        val text = description ?: configKey.description
        if (!update(shopId, configKey.key, jsonElement, text)) {
            engine.writeLock.lock(PlatformLocks.CONFIG_ROW_INSERT)
            if (!update(shopId, configKey.key, jsonElement, text)) {
                queries.insertValue(shopId, configKey.key, jsonElement, text, currentTimeStamp())
            }
        }
        logger.debug("Set configuration: shopId=$shopId, key=${configKey.key}, value=$value")
    }

    private fun update(
        shopId: Long,
        key: String,
        value: JsonElement,
        description: String?,
    ): Boolean = queries.updateValue(value, description, currentTimeStamp(), shopId, key).value > 0L

    override fun getAllSettings(shopId: Long): Map<String, JsonElement> = queries.selectAllForShop(shopId).executeAsList().associate { it.key to it.value_ }

    override fun getAllSettingsAsStrings(shopId: Long): Map<String, String> =
        queries.selectAllForShop(shopId).executeAsList().associate { it.key to asString(it.value_) }

    override fun initializeDefaults(shopId: Long) {
        engine.writeLock.lock(PlatformLocks.CONFIG_ROW_INSERT)
        ConfigKey.entries.forEach { configKey ->
            queries.insertDefaultIfAbsent(
                shopId,
                configKey.key,
                valueToJsonElement(configKey.defaultValue),
                configKey.description,
                currentTimeStamp(),
            )
        }
        logger.info("Initialized default configuration for shopId=$shopId")

        contributors.forEach { it.afterDefaultsInitialized(shopId) }
    }

    override fun deleteSetting(
        shopId: Long,
        key: String,
    ): Int = queries.deleteOne(shopId, key).value.toInt()

    override fun deleteAllSettings(shopId: Long): Int = queries.deleteAllForShop(shopId).value.toInt()

    private fun asString(element: JsonElement): String =
        when (element) {
            is JsonPrimitive -> element.contentOrNull ?: element.toString()
            is JsonObject, is JsonArray -> element.toString()
        }

    /** Converts a value to JsonElement with automatic type detection. */
    private fun valueToJsonElement(value: Any): JsonElement =
        when (value) {
            is JsonElement -> value
            is Boolean -> JsonPrimitive(value)
            is Number -> JsonPrimitive(value)
            is String -> {
                // Try to parse as JSON if it looks like JSON
                val trimmed = value.trim()
                if (trimmed.startsWith("{") || trimmed.startsWith("[")) {
                    try {
                        Json.parseToJsonElement(trimmed)
                    } catch (e: Exception) {
                        logger.debug("Not valid JSON, storing as string: ${e.message}")
                        JsonPrimitive(value)
                    }
                } else {
                    JsonPrimitive(value)
                }
            }

            else -> JsonPrimitive(value.toString())
        }
}
