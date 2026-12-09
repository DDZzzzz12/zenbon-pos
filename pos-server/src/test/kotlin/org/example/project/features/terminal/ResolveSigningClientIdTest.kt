package org.example.project.features.terminal

import org.example.project.core.domain.enums.setup.TseMode
import org.example.project.core.error.PosErrorCode
import org.example.project.features.terminal.domain.TSE_DISABLED_CLIENT_ID
import org.example.project.features.terminal.domain.repository.TerminalRepository
import org.example.project.features.terminal.domain.resolveSigningClientId
import org.example.project.infrastructure.errors.PosException
import org.example.project.testutils.seed.TestDbScope
import org.example.project.testutils.seed.platform.till
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

/**
 * `resolveSigningClientId` is `requireSigningTerminal(...).clientId` in NORMAL/SIMULATION, and in
 * DISABLED lets a device that is no registered till through with a placeholder (nothing is signed). On TestDb.
 */
@Tag("testdb")
@DisplayName("resolveSigningClientId")
class ResolveSigningClientIdTest {
    private lateinit var db: TestDbScope
    private lateinit var repo: TerminalRepository
    private var shopId = 0L

    @BeforeEach
    fun setup() {
        db = TestDbScope.open()
        repo = db.seed.repository()
        shopId = db.seed.shop().shopId
    }

    @AfterEach
    fun teardown() = db.close()

    private fun till(
        active: Boolean = true,
        registered: Boolean = true,
    ) = db.seed.till("dev-1", "TER-001", "Kasse 1", shopId, active = active, tseClientRegistered = registered)

    private fun resolve(
        device: String,
        mode: TseMode,
    ) = db.seed.read { resolveSigningClientId(repo, device, mode) }

    @Test
    fun `NORMAL and SIMULATION refuse admin-web and an unknown device exactly like requireSigningTerminal`() {
        listOf(TseMode.NORMAL, TseMode.SIMULATION).forEach { mode ->
            assertEquals(PosErrorCode.AUTH_FORBIDDEN, assertFailsWith<PosException> { resolve("admin-web-x", mode) }.code)
            assertEquals(PosErrorCode.CARD_TERMINAL_NOT_FOUND, assertFailsWith<PosException> { resolve("nope", mode) }.code)
        }
    }

    @Test
    fun `NORMAL refuses a TSE-unregistered till, DISABLED does not`() {
        till(registered = false)
        assertEquals(PosErrorCode.TERMINAL_NOT_TSE_REGISTERED, assertFailsWith<PosException> { resolve("dev-1", TseMode.NORMAL) }.code)
        assertEquals("TER-001", resolve("dev-1", TseMode.DISABLED))
    }

    @Test
    fun `a registered till keeps its own client id in every mode`() {
        till()
        TseMode.entries.forEach { assertEquals("TER-001", resolve("dev-1", it)) }
    }

    @Test
    fun `DISABLED lets admin-web and an unknown device through with the placeholder`() {
        assertEquals(TSE_DISABLED_CLIENT_ID, resolve("admin-web-x", TseMode.DISABLED))
        assertEquals(TSE_DISABLED_CLIENT_ID, resolve("unknown", TseMode.DISABLED))
    }

    @Test
    fun `a deactivated till is refused even when DISABLED`() {
        till(active = false)
        assertFailsWith<PosException> { resolve("dev-1", TseMode.DISABLED) }
        Unit
    }
}
