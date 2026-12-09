package org.example.project.testutils.seed

import kotlinx.coroutines.runBlocking
import org.example.project.core.config.ShopConfigurationManager
import org.example.project.core.domain.dto.tse.TseConfigDto
import org.example.project.core.domain.enums.setup.TseMode
import org.example.project.features.setup.database.tables.ConfigKey
import org.example.project.features.setup.domain.repository.ShopInfoRepository

// Shop settings a test pins on [TestSeed] (step 5 S4c), the TestDb twins of `TestData.setTseMode` and
// `setRoundRobinAssignment`. They go through `ShopConfigurationManager` and its process-wide cache, so they need the
// app's Koin running on this engine (inside `testDbApp`), and every test that cares sets them itself.

/** `TestData.setTseMode`: a new shop, then the TSE configuration in [mode]. */
fun TestSeed.setTseMode(mode: TseMode) {
    shop()
    runBlocking { ShopConfigurationManager.setTseConfig(TseConfigDto.TseConfig(timeAdminPin = "12345", mode = mode)) }
}

/**
 * `TestData.setRoundRobinAssignment`: ORDER_RULES on the first shop (one is created when there is none), with
 * `employeeSelectionOnFreeTable` false, the rotation cursor cleared and the cache refreshed.
 */
fun TestSeed.setRoundRobinAssignment(enabled: Boolean) {
    val shopId = read { repository<ShopInfoRepository>().first() }?.shopId ?: shop().shopId
    setting(shopId, ConfigKey.ORDER_RULES, """{"employeeSelectionOnFreeTable":false,"roundRobinAssignment":$enabled}""")
    runBlocking {
        ShopConfigurationManager.setOrderRotationCursor(null)
        ShopConfigurationManager.refreshConfiguration()
    }
}
