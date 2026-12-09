package org.example.project.core.config

import kotlinx.coroutines.runBlocking
import org.example.project.core.domain.enums.terminal.TerminalRole
import org.example.project.features.setup.database.tables.ConfigKey
import org.example.project.testutils.seed.TestDbScope
import org.example.project.testutils.seed.platform.firstShopId
import org.example.project.testutils.seed.platform.setBrowserStationRoles
import org.example.project.testutils.seed.testDbApp
import org.junit.jupiter.api.Tag
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * `getBrowserStationRoles` is the enforcement input: whatever is stored, it must fail CLOSED
 * (an empty set) and never throw.
 */
@Tag("testdb")
class BrowserStationRolesParsingTest {
    private fun TestDbScope.store(raw: String): Set<TerminalRole> {
        seed.setBrowserStationRoles(emptySet()) // ensures the shop row exists
        seed.setting(seed.firstShopId(), ConfigKey.BROWSER_STATIONS, raw)
        return runBlocking {
            ShopConfigurationManager.refreshConfiguration()
            ShopConfigurationManager.getBrowserStationRoles()
        }
    }

    @Test
    fun `well-formed roles are returned`() =
        testDbApp { _, db ->
            assertEquals(setOf(TerminalRole.CASHIER), db.store("""{"roles":["CASHIER"]}"""))
        }

    @Test
    fun `unknown and ineligible roles are dropped`() =
        testDbApp { _, db ->
            assertEquals(setOf(TerminalRole.ORDER_STATION), db.store("""{"roles":["NOPE","ORDER_STATION","ORDER_DISPLAY"]}"""))
        }

    @Test
    fun `a non-object value is empty`() =
        testDbApp { _, db ->
            assertEquals(emptySet(), db.store("""["CASHIER"]"""))
            assertEquals(emptySet(), db.store("\"CASHIER\""))
        }

    @Test
    fun `malformed json is empty`() =
        testDbApp { _, db ->
            assertEquals(emptySet(), db.store("{roles: [CASHIER"))
        }

    @Test
    fun `a roles value that is not an array takes the exception path and is empty`() =
        testDbApp { _, db ->
            assertEquals(emptySet(), db.store("""{"roles":"CASHIER"}"""))
            assertEquals(emptySet(), db.store("""{"roles":[{"a":1}]}"""))
        }
}
