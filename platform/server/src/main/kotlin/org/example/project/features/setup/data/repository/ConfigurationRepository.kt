/**
 * Repository for managing shop configuration settings using key-value storage.
 *
 * Provides type-safe access to configuration settings stored as key-value pairs
 * in the database. Handles parsing and validation of different value types. Plain data access:
 * never opens a transaction, so callers run it inside their own.
 *
 * @since 1.0.0
 * @author Generated with Claude Code
 */
package org.example.project.features.setup.data.repository

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import org.example.project.features.setup.database.tables.ConfigKey

interface ConfigurationRepository {
    /**
     * Gets a raw configuration value as JsonElement, preserving JSON structure (objects, arrays,
     * primitives). Null when the row does not exist.
     */
    fun getSetting(
        shopId: Long,
        key: String,
    ): JsonElement?

    /**
     * Gets a raw configuration value as string: primitives unwrapped, objects/arrays as their JSON text.
     */
    fun getSettingAsString(
        shopId: Long,
        key: String,
    ): String?

    /** Gets a string configuration value, falling back to [ConfigKey.defaultValue] when missing. */
    fun getStringSetting(
        shopId: Long,
        configKey: ConfigKey,
    ): String

    /** Gets a JSON object configuration value; null if missing or not an object. */
    fun getJsonObjectSetting(
        shopId: Long,
        configKey: ConfigKey,
    ): JsonObject?

    /** Gets a JSON array configuration value; null if missing or not an array. */
    fun getJsonArraySetting(
        shopId: Long,
        configKey: ConfigKey,
    ): JsonArray?

    /**
     * Sets a configuration value (upsert). Strings starting with `{` or `[` are parsed as JSON (a parse
     * failure stores the string), numbers and booleans are stored as JSON numbers/booleans.
     */
    fun setSetting(
        shopId: Long,
        configKey: ConfigKey,
        value: Any,
        description: String? = null,
    )

    /** Gets all settings for a shop as raw JsonElements. */
    fun getAllSettings(shopId: Long): Map<String, JsonElement>

    /** Gets all settings for a shop as strings (primitives unwrapped, objects/arrays as JSON text). */
    fun getAllSettingsAsStrings(shopId: Long): Map<String, String>

    /** Initializes default settings for a shop if they don't exist. */
    fun initializeDefaults(shopId: Long)

    /** Deletes a specific setting; returns the number of rows deleted. */
    fun deleteSetting(
        shopId: Long,
        key: String,
    ): Int

    /** Deletes all settings for a shop; returns the number of rows deleted. */
    fun deleteAllSettings(shopId: Long): Int
}
