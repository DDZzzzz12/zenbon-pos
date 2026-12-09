package org.example.project.features.auth

import kotlinx.coroutines.runBlocking
import org.example.project.db.Isolation
import org.example.project.db.Transactor
import org.example.project.features.auth.data.TemporarySessionStore
import org.example.project.features.auth.data.service.TemporarySessionServiceImpl
import org.example.project.testutils.seed.TestDbScope
import org.example.project.testutils.seed.platform.groupCapabilityResolver
import org.example.project.testutils.seed.platform.setPin
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * A step-up is lent only once the transaction that checked the approver has committed: the in-memory
 * [TemporarySessionStore] is written after `tx.run` returns, never inside it, so a transaction that
 * fails at commit leaves no session behind that the database never agreed to. On TestDb.
 */
@Tag("testdb")
@DisplayName("Temporary sessions are stored after the transaction commits")
class TemporarySessionAfterCommitTest {
    private val deviceId = "temporary-session-after-commit"
    private lateinit var db: TestDbScope

    @BeforeEach
    fun setUp() {
        db = TestDbScope.open()
    }

    @AfterEach
    fun tearDown() {
        TemporarySessionStore.getSessionByDevice(deviceId)?.let { TemporarySessionStore.removeSession(it.sessionId) }
        db.close()
    }

    /** Runs every block on [delegate], then throws after the [failingRun]-th one, as a failed commit would. */
    private class FailingCommitTransactor(
        private val delegate: Transactor,
        private val failingRun: Int,
    ) : Transactor {
        private var runs = 0

        override suspend fun <T> run(
            write: Boolean,
            isolation: Isolation,
            block: () -> T,
        ): T {
            val result = delegate.run(write, isolation, block)
            runs++
            if (runs == failingRun) throw IllegalStateException("simulated commit failure")
            return result
        }

        override suspend fun <T> runIndependent(block: () -> T): T = delegate.runIndependent(block)

        override fun isInTransaction(): Boolean = delegate.isInTransaction()
    }

    private fun managerWithPin(): String {
        val manager = db.seed.manager()
        db.seed.setPin(manager.id, "4321")
        return manager.id.toString()
    }

    private fun service(tx: Transactor) = TemporarySessionServiceImpl(db.seed.repository(), db.groupCapabilityResolver(), tx)

    private suspend fun signIn(service: TemporarySessionServiceImpl) =
        service.createSession(
            managerUsername = "manager",
            managerPin = "4321",
            deviceId = deviceId,
            requestingEmployeeId = "requesting-cashier",
            requestedCapability = null,
            onStation = false,
        )

    @Test
    fun `a committed sign-in is stored for the device`() =
        runBlocking {
            val managerId = managerWithPin()

            val response = signIn(service(db.engine.transactor))

            val stored = assertNotNull(TemporarySessionStore.getSessionByDevice(deviceId))
            assertEquals(response.sessionId, stored.sessionId)
            assertEquals(managerId, stored.managerId)
        }

    @Test
    fun `a sign-in whose transaction fails at commit lends nothing`() =
        runBlocking {
            managerWithPin()
            // Run 1 is the approver lookup outside the main transaction; run 2 is the main one.
            val failing = service(FailingCommitTransactor(db.engine.transactor, failingRun = 2))

            val refused = runCatching { signIn(failing) }

            assertTrue(refused.isFailure, "the simulated commit failure must reach the caller")
            assertNull(
                TemporarySessionStore.getSessionByDevice(deviceId),
                "a session was stored although its transaction never committed",
            )
        }
}
