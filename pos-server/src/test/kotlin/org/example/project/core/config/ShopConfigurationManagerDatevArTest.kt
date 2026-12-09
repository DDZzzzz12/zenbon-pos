package org.example.project.core.config

import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.encodeToJsonElement
import kotlinx.serialization.json.put
import org.example.project.core.domain.dto.salesinvoice.ArNumberingConfigDto
import org.example.project.core.domain.enums.datev.Kontenrahmen
import org.example.project.core.utils.datev.DatevAccountMappingDefaults
import org.example.project.features.setup.database.tables.ConfigKey
import org.example.project.testutils.seed.TestDbScope
import org.example.project.testutils.seed.firstShop
import org.example.project.testutils.seed.testDbApp
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull

/**
 * Pins the two reads `getDatevAccountMapping()` and `getArNumbering()` on the real manager before
 * they move out of it (Task 12): stored row decoded, no row, undecodable row.
 */
@Tag("testdb")
@DisplayName("ShopConfigurationManager: DATEV mapping and AR numbering reads")
class ShopConfigurationManagerDatevArTest {
    private fun TestDbScope.store(
        key: ConfigKey,
        blob: JsonElement?,
    ) {
        val shopId = seed.firstShop().shopId
        if (blob == null) seed.deleteSetting(shopId, key) else seed.setting(shopId, key, blob, "characterisation")
        runBlocking { ShopConfigurationManager.refreshConfiguration() }
    }

    private fun scenario(block: TestDbScope.() -> Unit) = testDbApp(setupData = { it.seed.shop() }) { _, db -> db.block() }

    private val defaultAr = ArNumberingConfigDto(prefix = "RG", startValue = 1, padding = 5)

    @Test
    fun `a stored DATEV mapping is decoded`() =
        scenario {
            val seed = DatevAccountMappingDefaults.seed(Kontenrahmen.SKR04, emptyList())
            store(ConfigKey.DATEV_ACCOUNT_MAPPING, Json.encodeToJsonElement(seed))
            val read = assertNotNull(runBlocking { ShopConfigurationManager.getDatevAccountMapping() })
            assertEquals(Kontenrahmen.SKR04, read.kontenrahmen)
        }

    @Test
    fun `no stored DATEV mapping reads as null`() =
        scenario {
            store(ConfigKey.DATEV_ACCOUNT_MAPPING, null)
            assertNull(runBlocking { ShopConfigurationManager.getDatevAccountMapping() })
        }

    @Test
    fun `an undecodable DATEV mapping reads as null`() =
        scenario {
            store(ConfigKey.DATEV_ACCOUNT_MAPPING, buildJsonObject { put("kontenrahmen", "NOT_A_CHART") })
            assertNull(runBlocking { ShopConfigurationManager.getDatevAccountMapping() })
        }

    @Test
    fun `a stored AR numbering is decoded`() =
        scenario {
            store(ConfigKey.AR_NUMBERING, Json.encodeToJsonElement(ArNumberingConfigDto("AR", 42, 7)))
            assertEquals(ArNumberingConfigDto("AR", 42, 7), runBlocking { ShopConfigurationManager.getArNumbering() })
        }

    @Test
    fun `a missing AR numbering row falls back to the default`() =
        scenario {
            store(ConfigKey.AR_NUMBERING, null)
            assertEquals(defaultAr, runBlocking { ShopConfigurationManager.getArNumbering() })
        }

    @Test
    fun `an undecodable AR numbering row falls back to the default`() =
        scenario {
            store(ConfigKey.AR_NUMBERING, buildJsonObject { put("prefix", "X") })
            assertEquals(defaultAr, runBlocking { ShopConfigurationManager.getArNumbering() })
        }
}
