package org.example.project.features.auth

import kotlinx.coroutines.runBlocking
import org.example.project.core.domain.enums.auth.Capability
import org.example.project.db.Isolation
import org.example.project.db.Transactor
import org.example.project.features.auth.data.TemporarySessionStore
import org.example.project.features.auth.data.service.ApprovalRequestServiceImpl
import org.example.project.testutils.seed.TestDbScope
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals

/**
 * The pending queue names each requester by employee number, read through the employee repository in
 * ONE transaction of the service's own [Transactor] for the whole queue. On TestDb.
 */
@Tag("testdb")
@DisplayName("Pending approvals resolve employee numbers through the repository")
class ApprovalRequestEmployeeNumberTest {
    private val raised = mutableListOf<String>()
    private lateinit var db: TestDbScope

    @BeforeEach
    fun setUp() {
        db = TestDbScope.open()
    }

    @AfterEach
    fun tearDown() {
        raised.forEach { TemporarySessionStore.removeRequest(it) }
        db.close()
    }

    /** Counts the transactions it is asked to run. */
    private class CountingTransactor(
        private val delegate: Transactor,
    ) : Transactor {
        var runs = 0

        override suspend fun <T> run(
            write: Boolean,
            isolation: Isolation,
            block: () -> T,
        ): T {
            runs++
            return delegate.run(write, isolation, block)
        }

        override suspend fun <T> runIndependent(block: () -> T): T = delegate.runIndependent(block)

        override fun isInTransaction(): Boolean = delegate.isInTransaction()
    }

    private suspend fun raise(
        service: ApprovalRequestServiceImpl,
        employeeId: String,
    ): String =
        service
            .createApprovalRequest(
                employeeId = employeeId,
                employeeNumber = "ignored",
                deviceId = "",
                terminalName = "",
                operation = "TRANSFER_ITEMS",
                requiredCapabilities = setOf(Capability.ORDER_WRITE),
                details = emptyMap(),
            ).also { raised += it }

    @Test
    fun `the pending list names each requester by employee number in one transaction`() =
        runBlocking {
            val first = db.seed.cashier(employeeNumber = "ARN-1", username = "arn_one")
            val second = db.seed.cashier(employeeNumber = "ARN-2", username = "arn_two")
            val tx = CountingTransactor(db.engine.transactor)
            val service = ApprovalRequestServiceImpl(emptyList(), db.seed.repository(), db.seed.repository(), tx)
            val firstRequest = raise(service, first.id.toString())
            val secondRequest = raise(service, second.id.toString())
            val unresolvable = raise(service, "not-a-uuid")
            tx.runs = 0

            val pending = service.getPendingRequests().associateBy { it.requestId }

            assertEquals("ARN-1", pending.getValue(firstRequest).requestingEmployeeNumber)
            assertEquals("ARN-2", pending.getValue(secondRequest).requestingEmployeeNumber)
            assertEquals("", pending.getValue(unresolvable).requestingEmployeeNumber, "an unresolvable id degrades to blank")
            assertEquals(1, tx.runs, "the whole queue's numbers come from one transaction of the service's Transactor")
        }
}
