package org.example.project.core.config

import org.example.project.core.domain.enums.setup.StartPageTarget
import org.example.project.features.setup.database.tables.ConfigKey
import org.example.project.testutils.seed.TestDbScope
import org.example.project.testutils.seed.platform.firstShopId
import org.example.project.testutils.seed.testDbApp
import org.junit.jupiter.api.Tag
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * On TestDb since step 5 S4j: the settings are written through the production `ConfigurationRepository` on the first
 * shop and the process-wide cache refreshed, as the H2 fixture helpers `setApiDocsEnabled`/`setStartPageDefault` did.
 */
@Tag("testdb")
class WebAccessSettingsTest {
    private suspend fun TestDbScope.writeWebAccess(
        key: ConfigKey,
        value: Any,
    ) {
        seed.setting(seed.firstShopId(), key, value)
        ShopConfigurationManager.refreshConfiguration()
    }

    private suspend fun TestDbScope.setApiDocsEnabled(enabled: Boolean) = writeWebAccess(ConfigKey.API_DOCS_ENABLED, enabled)

    private suspend fun TestDbScope.setStartPageDefault(target: StartPageTarget) = writeWebAccess(ConfigKey.START_PAGE_DEFAULT, target.wire)

    /** The config cache is process-wide and outlives each test DB — every test that reads these must set them. */
    private suspend fun TestDbScope.clearWebAccessSettings() {
        setApiDocsEnabled(false)
        setStartPageDefault(StartPageTarget.NONE)
    }

    @Test
    fun `defaults are docs off and no start-page default`() =
        testDbApp(setupData = { it.seed.shop() }) { _, db ->
            db.clearWebAccessSettings()
            assertFalse(ShopConfigurationManager.isApiDocsSettingEnabled())
            assertEquals(StartPageTarget.NONE, ShopConfigurationManager.getStartPageDefault())
        }

    @Test
    fun `fresh-install defaults are pinned`() {
        assertEquals("false", ConfigKey.API_DOCS_ENABLED.defaultValue)
        assertEquals("none", ConfigKey.START_PAGE_DEFAULT.defaultValue)
    }

    @Test
    fun `stored values are read back`() =
        testDbApp(setupData = { it.seed.shop() }) { _, db ->
            try {
                db.setApiDocsEnabled(true)
                db.setStartPageDefault(StartPageTarget.ADMIN)
                assertTrue(ShopConfigurationManager.isApiDocsSettingEnabled())
                assertEquals(StartPageTarget.ADMIN, ShopConfigurationManager.getStartPageDefault())
            } finally {
                db.clearWebAccessSettings()
            }
        }
}
