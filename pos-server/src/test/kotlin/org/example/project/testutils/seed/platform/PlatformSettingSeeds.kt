package org.example.project.testutils.seed.platform

import kotlinx.coroutines.runBlocking
import org.example.project.core.config.ShopConfigurationManager
import org.example.project.core.domain.enums.terminal.TerminalRole
import org.example.project.features.setup.database.tables.ConfigKey
import org.example.project.testutils.seed.TestSeed

// Platform shop settings a test pins on [TestSeed] (step 5 S4g), the TestDb twin of `TestData.setBrowserStationRoles`.
// Like `setRoundRobinAssignment` (S4c) it writes the FIRST shop's setting and refreshes `ShopConfigurationManager`'s
// process-wide cache, so it needs the app's Koin on this engine (inside `testDbApp`), and every test that cares sets it.

/** BROWSER_STATIONS on the first shop (one is created when there is none), then the cache refreshed. */
fun TestSeed.setBrowserStationRoles(roles: Set<TerminalRole>) {
    val array = roles.joinToString(",") { "\"${it.name}\"" }
    setting(firstShopId(), ConfigKey.BROWSER_STATIONS, """{"roles":[$array]}""")
    runBlocking { ShopConfigurationManager.refreshConfiguration() }
}
