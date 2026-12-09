package org.example.project.features.startpage

import org.example.project.core.config.ShopConfigurationManager
import org.example.project.core.domain.enums.terminal.TerminalRole
import org.example.project.testutils.seed.TestDbScope
import org.example.project.testutils.seed.platform.setBrowserStationRoles
import org.example.project.testutils.seed.routes.clearWebAccessSettings
import org.example.project.testutils.seed.routesrest.setApiDocsEnabled
import org.example.project.testutils.seed.testDbApp
import org.junit.jupiter.api.Tag
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

/** The settings live in the process-wide ShopConfigurationManager cache, so each test resets them. */
@Tag("testdb")
class WebEntryRegistryTest {
    private fun reset(db: TestDbScope) {
        db.seed.clearWebAccessSettings()
        db.seed.setBrowserStationRoles(emptySet())
    }

    private suspend fun posLabelFor(
        db: TestDbScope,
        roles: Set<TerminalRole>,
    ): String? {
        db.seed.setBrowserStationRoles(roles)
        return WebEntryRegistry
            .available(ShopConfigurationManager)
            .firstOrNull { it.id == WebEntryRegistry.POS.id }
            ?.labelKey
    }

    @Test
    fun `the pos label names the enabled roles`() =
        testDbApp(setupData = { db -> db.seed.shop() }) { _, db ->
            try {
                assertNull(posLabelFor(db, emptySet()))
                assertEquals(StartPageStrings.POS_CASHIER, posLabelFor(db, setOf(TerminalRole.CASHIER)))
                assertEquals(StartPageStrings.POS_STATION, posLabelFor(db, setOf(TerminalRole.ORDER_STATION)))
                assertEquals(
                    StartPageStrings.POS_BOTH,
                    posLabelFor(db, setOf(TerminalRole.CASHIER, TerminalRole.ORDER_STATION)),
                )
            } finally {
                reset(db)
            }
        }

    @Test
    fun `api docs follow the setting`() =
        testDbApp(setupData = { db -> db.seed.shop() }) { _, db ->
            try {
                reset(db)
                val hidden = WebEntryRegistry.available(ShopConfigurationManager).map { it.id }
                assertEquals(listOf("admin", "manual"), hidden)
                db.seed.setApiDocsEnabled(true)
                val shown = WebEntryRegistry.available(ShopConfigurationManager).map { it.id }
                assertEquals(listOf("admin", "manual", "api_docs"), shown)
            } finally {
                reset(db)
            }
        }
}
