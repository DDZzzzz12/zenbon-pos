package org.example.project.testutils.seed.services

import kotlinx.coroutines.runBlocking
import org.example.project.core.config.ShopConfigurationManager
import org.example.project.features.setup.database.tables.ConfigKey
import org.example.project.testutils.seed.TestSeed
import org.example.project.testutils.seed.firstShopOrNull

/**
 * `TestData.setApiDocsEnabled` on [TestSeed] (step 5 S4l): `API_DOCS_ENABLED` on the first shop (one is created when
 * there is none) through the configuration repository, then the process-wide `ShopConfigurationManager` cache
 * refreshed. Needs the app's Koin on this engine (inside `testDbApp`); the cache outlives the test, so a test that turns
 * it on turns it off again.
 */
fun TestSeed.setApiDocsEnabled(enabled: Boolean) {
    val shopId = (firstShopOrNull() ?: shop()).shopId
    setting(shopId, ConfigKey.API_DOCS_ENABLED, enabled)
    runBlocking { ShopConfigurationManager.refreshConfiguration() }
}
