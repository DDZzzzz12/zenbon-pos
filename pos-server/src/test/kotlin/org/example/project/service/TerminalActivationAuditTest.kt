package org.example.project.service

import kotlinx.coroutines.runBlocking
import kotlinx.datetime.LocalDateTime
import org.example.project.core.config.IShopConfigurationManager
import org.example.project.core.domain.enums.setup.TseMode
import org.example.project.features.terminal.data.service.TerminalServiceImpl
import org.example.project.features.tse.domain.provider.TseAdminProvider
import org.example.project.testutils.seed.TestDbScope
import org.example.project.testutils.seed.bool
import org.example.project.testutils.seed.fiscal.transactionAuditRows
import org.example.project.testutils.seed.services.asLocalDateTime
import org.example.project.testutils.seed.services.closeAudited
import org.example.project.testutils.seed.services.openAuditedScope
import org.example.project.testutils.seed.services.terminalService
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import java.lang.reflect.Proxy
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * Real-TSE QA rt14 (d): deactivating and reactivating a terminal stamped `lastSeenAt`, so a till no
 * device had ever contacted read "seen today", and neither action wrote an audit row although each
 * decides which till may sign. On TestDb.
 */
@Tag("testdb")
@DisplayName("Terminal deactivate/reactivate — audited, and never mistaken for device contact")
class TerminalActivationAuditTest {
    /** A last-seen time far from now, so any re-stamp is visible. */
    private val longAgo = LocalDateTime(2020, 1, 2, 3, 4, 5)

    private lateinit var db: TestDbScope

    @BeforeEach
    fun setup() {
        db = openAuditedScope()
    }

    @AfterEach
    fun teardown() = db.closeAudited()

    private val noDevice: TseAdminProvider =
        Proxy.newProxyInstance(
            TseAdminProvider::class.java.classLoader,
            arrayOf(TseAdminProvider::class.java),
        ) { _, method, _ -> throw UnsupportedOperationException("TseAdminProvider.${method.name} is not used here") } as TseAdminProvider

    private val disabledTse: IShopConfigurationManager =
        Proxy.newProxyInstance(
            IShopConfigurationManager::class.java.classLoader,
            arrayOf(IShopConfigurationManager::class.java),
        ) { _, method, _ ->
            when (method.name) {
                "getTseMode" -> TseMode.DISABLED
                "toString" -> "Config"
                "hashCode" -> 0
                "equals" -> false
                else -> throw UnsupportedOperationException("IShopConfigurationManager.${method.name} is not used here")
            }
        } as IShopConfigurationManager

    private fun service(): TerminalServiceImpl = db.terminalService(noDevice, disabledTse)

    private fun terminal(active: Boolean): Long =
        db.seed.rows.insert(
            "terminals",
            "device_id" to null,
            "terminal_id" to "TER-004",
            "registered_at" to longAgo,
            "last_seen_at" to longAgo,
            "is_active" to active,
        )

    private fun actor(): String =
        db.seed
            .admin()
            .id
            .toString()

    private fun rows(operation: String) = db.transactionAuditRows().filter { it.operation == operation }

    /** The stored `is_active` and `last_seen_at` of terminal [id]. */
    private fun stored(id: Long): Pair<Boolean, LocalDateTime?> =
        db.sql.rows("SELECT is_active, last_seen_at FROM terminals WHERE id = ?", id).single().let {
            it.bool("is_active") to it["last_seen_at"].asLocalDateTime()
        }

    @Test
    fun `deactivate leaves lastSeenAt alone and writes one DEACTIVATE_TERMINAL row naming the terminal`() {
        val id = terminal(active = true)
        val actor = actor()

        runBlocking { service().deactivateTerminal(actor, id) }

        val (isActive, lastSeenAt) = stored(id)
        assertFalse(isActive)
        assertEquals(longAgo, lastSeenAt, "an operator's click is not device contact")
        val row = rows("DEACTIVATE_TERMINAL").single()
        assertEquals("TERMINAL", row.entityType)
        assertEquals(id.toString(), row.entityId)
        assertEquals("TER-004", row.entityName)
        assertEquals(actor, row.employeeId)
        assertTrue(row.changesSummary.orEmpty().startsWith("SUCCESS"), row.changesSummary)
    }

    @Test
    fun `reactivate leaves lastSeenAt alone and writes one REACTIVATE_TERMINAL row naming the terminal`() {
        val id = terminal(active = false)
        val actor = actor()

        runBlocking { service().reactivateTerminal(actor, id) }

        val (isActive, lastSeenAt) = stored(id)
        assertTrue(isActive)
        assertEquals(longAgo, lastSeenAt, "an operator's click is not device contact")
        val row = rows("REACTIVATE_TERMINAL").single()
        assertEquals(id.toString(), row.entityId)
        assertEquals("TER-004", row.entityName)
        assertTrue(row.changesSummary.orEmpty().startsWith("SUCCESS"), row.changesSummary)
    }

    @Test
    fun `a deactivate of an unknown terminal is audited as a failure naming the id asked for`() {
        val actor = actor()

        runCatching { runBlocking { service().deactivateTerminal(actor, 999L) } }

        val row = rows("DEACTIVATE_TERMINAL").single()
        assertEquals("999", row.entityId)
        assertTrue(row.changesSummary.orEmpty().startsWith("FAILED"), row.changesSummary)
    }
}
