package org.example.project.features.setup

import app.cash.sqldelight.db.QueryResult
import app.cash.sqldelight.db.SqlCursor
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.example.project.db.DatabaseEngine
import org.example.project.db.DbErrorKind
import org.example.project.features.setup.data.repository.ConfigurationRepository
import org.example.project.features.setup.data.repository.ConfigurationRepositoryImpl
import org.example.project.features.setup.database.tables.ConfigKey
import org.example.project.features.setup.domain.repository.ConfigurationContributor
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull

/**
 * Behaviour [ConfigurationRepositoryImpl] must show on every engine. Subclasses supply a fresh, empty
 * database with the platform schema per test through [newEngine]. Every call runs inside the engine's own
 * write transaction, as the services run it. Shop 1 is seeded with raw SQL.
 */
abstract class ConfigurationRepositoryContract {
    abstract fun newEngine(): DatabaseEngine

    /** Cleanup that must run once the engine is closed (deleting a database file). */
    protected open fun afterEngineClosed() = Unit

    protected lateinit var engine: DatabaseEngine
    protected lateinit var repository: ConfigurationRepository
    protected val contributor = RecordingContributor()

    @BeforeEach
    fun setUpContract() {
        engine = newEngine()
        write { insertShop(1L) }
        repository = ConfigurationRepositoryImpl(engine, listOf(contributor))
    }

    @AfterEach
    fun closeEngine() {
        engine.close()
        afterEngineClosed()
    }

    protected fun <T> write(block: () -> T): T = runBlocking { engine.transactor.run(write = true, block = block) }

    protected fun insertShop(id: Long) {
        engine.driver.execute(
            null,
            "INSERT INTO shop_info (shop_id, shop_name, shop_address, shop_city, zip_code, shop_country, shop_phone, create_at) " +
                "VALUES ($id, 'Shop $id', 'Street 1', 'Berlin', 10115, 'DE', '030', '2026-11-05 08:00:00')",
            0,
        )
    }

    protected fun rowCount(shopId: Long = 1L): Long =
        write {
            val count = { cursor: SqlCursor ->
                cursor.next()
                QueryResult.Value(cursor.getLong(0)!!)
            }
            engine.driver.executeQuery(null, "SELECT COUNT(*) FROM shop_configuration WHERE shop_id = $shopId", count, 0).value
        }

    private fun textOf(sql: String): String? = write { textInTransaction(sql) }

    /** For a caller already inside a transaction (a nested [write] would open a second one). */
    private fun textInTransaction(sql: String): String? {
        val one = { cursor: SqlCursor ->
            cursor.next()
            QueryResult.Value(cursor.getString(0))
        }
        return engine.driver.executeQuery(null, sql, one, 0).value
    }

    @Test
    fun `getters on a missing key return null or the default`() {
        write {
            assertNull(repository.getSetting(1, "nope"))
            assertNull(repository.getSettingAsString(1, "nope"))
            assertEquals(ConfigKey.API_DOCS_ENABLED.defaultValue, repository.getStringSetting(1, ConfigKey.API_DOCS_ENABLED))
            assertNull(repository.getJsonObjectSetting(1, ConfigKey.API_DOCS_ENABLED))
            assertNull(repository.getJsonArraySetting(1, ConfigKey.API_DOCS_ENABLED))
            assertEquals(emptyMap(), repository.getAllSettings(1))
        }
    }

    @Test
    fun `values round-trip type-exact`() {
        val cases: List<Pair<Any, JsonElement>> =
            listOf(
                JsonPrimitive("31") to JsonPrimitive("31"),
                JsonPrimitive(31) to JsonPrimitive(31),
                JsonPrimitive(true) to JsonPrimitive(true),
                JsonPrimitive("") to JsonPrimitive(""),
                buildJsonObject { put("a", 1) } to buildJsonObject { put("a", 1) },
                JsonArray(emptyList()) to JsonArray(emptyList()),
                "{\"enabled\":true}" to buildJsonObject { put("enabled", true) },
                "{broken" to JsonPrimitive("{broken"),
            )
        cases.forEach { (input, expected) ->
            write { repository.setSetting(1, ConfigKey.API_DOCS_ENABLED, input) }
            assertEquals(expected, write { repository.getSetting(1, ConfigKey.API_DOCS_ENABLED.key) }, "input $input")
        }
        assertEquals(1L, rowCount())
    }

    @Test
    fun `getSettingAsString is the same for a string and a number`() {
        write { repository.setSetting(1, ConfigKey.API_DOCS_ENABLED, JsonPrimitive("31")) }
        assertEquals("31", write { repository.getSettingAsString(1, ConfigKey.API_DOCS_ENABLED.key) })
        write { repository.setSetting(1, ConfigKey.API_DOCS_ENABLED, JsonPrimitive(31)) }
        assertEquals("31", write { repository.getSettingAsString(1, ConfigKey.API_DOCS_ENABLED.key) })
        write { repository.setSetting(1, ConfigKey.API_DOCS_ENABLED, "[1,2]") }
        assertEquals("[1,2]", write { repository.getSettingAsString(1, ConfigKey.API_DOCS_ENABLED.key) })
    }

    @Test
    fun `typed getters honour the stored shape`() {
        write { repository.setSetting(1, ConfigKey.API_DOCS_ENABLED, "{\"a\":1}") }
        assertEquals(JsonObject(mapOf("a" to JsonPrimitive(1))), write { repository.getJsonObjectSetting(1, ConfigKey.API_DOCS_ENABLED) })
        assertNull(write { repository.getJsonArraySetting(1, ConfigKey.API_DOCS_ENABLED) })
        assertEquals("{\"a\":1}", write { repository.getStringSetting(1, ConfigKey.API_DOCS_ENABLED) })
    }

    @Test
    fun `a second setSetting overwrites and leaves one row`() {
        write { repository.setSetting(1, ConfigKey.API_DOCS_ENABLED, "true") }
        write { repository.setSetting(1, ConfigKey.API_DOCS_ENABLED, "false", "custom") }

        assertEquals("false", write { repository.getSettingAsString(1, ConfigKey.API_DOCS_ENABLED.key) })
        assertEquals(1L, rowCount())
        assertEquals("custom", textOf("SELECT description FROM shop_configuration WHERE shop_id = 1"))
    }

    @Test
    fun `description defaults to the key description`() {
        write { repository.setSetting(1, ConfigKey.API_DOCS_ENABLED, "true") }
        assertEquals(ConfigKey.API_DOCS_ENABLED.description, textOf("SELECT description FROM shop_configuration WHERE shop_id = 1"))
    }

    @Test
    fun `getAllSettings and getAllSettingsAsStrings list one shop`() {
        write {
            repository.setSetting(1, ConfigKey.API_DOCS_ENABLED, "true")
            repository.setSetting(1, ConfigKey.VOUCHER_CONFIG, "{\"x\":2}")
        }
        val all = write { repository.getAllSettings(1) }
        assertEquals(setOf(ConfigKey.API_DOCS_ENABLED.key, ConfigKey.VOUCHER_CONFIG.key), all.keys)
        assertEquals(JsonPrimitive("true"), all[ConfigKey.API_DOCS_ENABLED.key])
        val strings = write { repository.getAllSettingsAsStrings(1) }
        assertEquals("true", strings[ConfigKey.API_DOCS_ENABLED.key])
        assertEquals("{\"x\":2}", strings[ConfigKey.VOUCHER_CONFIG.key])
    }

    @Test
    fun `initializeDefaults writes every key once, keeps existing values and notifies once per call`() {
        write { repository.setSetting(1, ConfigKey.API_DOCS_ENABLED, "true") }
        contributor.reset()

        write { repository.initializeDefaults(1) }
        assertEquals(ConfigKey.entries.size.toLong(), rowCount())
        assertEquals("true", write { repository.getSettingAsString(1, ConfigKey.API_DOCS_ENABLED.key) })
        assertEquals(listOf(1L), contributor.initialized)

        write { repository.initializeDefaults(1) }
        assertEquals(ConfigKey.entries.size.toLong(), rowCount())
        assertEquals(listOf(1L, 1L), contributor.initialized)
    }

    @Test
    fun `a contributor sees the write before the row exists`() {
        var rowsSeen = -1L
        val probing =
            object : ConfigurationContributor {
                override fun onSettingWritten(
                    key: ConfigKey,
                    raw: String,
                ) {
                    rowsSeen = textInTransaction("SELECT COUNT(*) FROM shop_configuration")!!.toLong()
                    contributor.written += key to raw
                }
            }
        val probed = ConfigurationRepositoryImpl(engine, listOf(probing))
        write { probed.setSetting(1, ConfigKey.API_DOCS_ENABLED, 31) }

        assertEquals(0L, rowsSeen)
        assertEquals(listOf(ConfigKey.API_DOCS_ENABLED to "31"), contributor.written)
    }

    @Test
    fun `deletes return the row counts`() {
        write {
            repository.setSetting(1, ConfigKey.API_DOCS_ENABLED, "true")
            repository.setSetting(1, ConfigKey.VOUCHER_CONFIG, "{}")
        }
        assertEquals(1, write { repository.deleteSetting(1, ConfigKey.API_DOCS_ENABLED.key) })
        assertEquals(0, write { repository.deleteSetting(1, ConfigKey.API_DOCS_ENABLED.key) })
        assertEquals(1, write { repository.deleteAllSettings(1) })
        assertEquals(0, write { repository.deleteAllSettings(1) })
    }

    @Test
    fun `a setting for an unknown shop is a foreign key violation`() {
        val failure = assertFailsWith<Throwable> { write { repository.setSetting(99, ConfigKey.API_DOCS_ENABLED, "true") } }
        assertEquals(DbErrorKind.FOREIGN_KEY_VIOLATION, engine.errors.kindOf(failure))
    }

    /** Records the contributor callbacks. */
    class RecordingContributor : ConfigurationContributor {
        val written = mutableListOf<Pair<ConfigKey, String>>()
        val initialized = mutableListOf<Long>()

        override fun onSettingWritten(
            key: ConfigKey,
            raw: String,
        ) {
            written += key to raw
        }

        override fun afterDefaultsInitialized(shopId: Long) {
            initialized += shopId
        }

        fun reset() {
            written.clear()
            initialized.clear()
        }
    }
}
