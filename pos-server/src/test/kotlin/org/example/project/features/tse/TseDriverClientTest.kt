package org.example.project.features.tse

import kotlinx.coroutines.runBlocking
import org.example.project.features.terminal.domain.models.TerminalRecord
import org.example.project.features.tse.data.provider.local.TseDriverClient
import org.example.project.testutils.seed.TestDbScope
import org.example.project.testutils.seed.fiscal.fiscal
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

/**
 * Which register the in-process TSE driver runs its unattended work for — the one answer used at
 * startup, after re-acquiring the device and for every self test.
 *
 * There used to be two copies, both falling back to *any* active terminal. On TSE 1.x a self test
 * against an unregistered client fails on the device as `WORM_ERROR_CLIENT_NOT_REGISTERED`, which
 * the driver classifies as a hardware error and tears the connection down — so the fallback did
 * strictly worse than having no client, which refuses before any device call.
 */
@Tag("testdb")
@DisplayName("TSE driver client — a registered active terminal, never a guess")
class TseDriverClientTest {
    private lateinit var db: TestDbScope

    private val repository by lazy { db.fiscal.terminalRepository() }
    private val driverClient by lazy { TseDriverClient(repository, db.engine.transactor) }

    @BeforeEach
    fun setup() {
        db = TestDbScope.open()
    }

    @AfterEach
    fun teardown() = db.close()

    private fun terminal(
        registered: Boolean,
        active: Boolean = true,
    ): TerminalRecord =
        db.seed.write {
            val created = repository.createUnbound(name = "Kasse", role = "CASHIER", fiscal = true)
            repository.setTseClientRegistered(created.id, registered)
            if (!active) repository.deactivate(created.id)
            repository.findById(created.id)!!
        }

    @Test
    fun `an active terminal the TSE knows is chosen over an earlier unregistered one`() {
        terminal(registered = false)
        val registered = terminal(registered = true)

        assertEquals(registered.clientId, runBlocking { driverClient.resolve() })
    }

    @Test
    fun `only unregistered terminals means no client, not a fallback`() {
        terminal(registered = false)

        assertNull(runBlocking { driverClient.resolve() })
    }

    @Test
    fun `a registered but deactivated terminal is not used`() {
        terminal(registered = true, active = false)

        assertNull(runBlocking { driverClient.resolve() })
    }
}
