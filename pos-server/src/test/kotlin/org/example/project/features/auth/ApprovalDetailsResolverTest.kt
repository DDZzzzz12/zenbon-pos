package org.example.project.features.auth

import kotlinx.coroutines.runBlocking
import org.example.project.core.domain.enums.auth.Capability
import org.example.project.core.domain.enums.order.ItemStatus
import org.example.project.features.auth.data.TemporarySessionStore
import org.example.project.features.auth.data.service.ApprovalRequestServiceImpl
import org.example.project.features.auth.domain.service.ApprovalDetailsResolver
import org.example.project.features.order.data.service.OrderApprovalDetailsResolver
import org.example.project.testutils.seed.TestDbScope
import org.example.project.testutils.seed.orderItemInSession
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse

/** On TestDb. */
@Tag("testdb")
@DisplayName("Approval request details are rendered through the resolver list")
class ApprovalDetailsResolverTest {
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

    private fun pendingDetails(
        service: ApprovalRequestServiceImpl,
        details: Map<String, String>,
    ): Map<String, String> =
        runBlocking {
            raised +=
                service.createApprovalRequest(
                    employeeId = "not-a-uuid",
                    employeeNumber = "X",
                    deviceId = "dev-adr",
                    terminalName = "T",
                    operation = "TRANSFER_ITEMS",
                    requiredCapabilities = setOf(Capability.ORDER_WRITE),
                    details = details,
                )
            service.getPendingRequests().single { it.requestId == raised.last() }.details
        }

    @Test
    fun `test_approval_details_resolved_via_resolver_list`() {
        val table = db.seed.table(tableNumber = "ADR_T")
        val session = db.seed.tableWithSession(tableNumber = "ADR_S")
        val itemId = db.seed.orderItemInSession(session.sessionId, ItemStatus.OPEN)
        val expectedItem =
            db.sql.string(
                "SELECT p.product_number || '-' || p.\"name\" FROM t_order_item i JOIN product p ON p.id = i.product_id WHERE i.id = ?",
                itemId,
            )
        val service =
            ApprovalRequestServiceImpl(
                listOf(orderDetailsResolver()),
                db.seed.repository(),
                db.seed.repository(),
                db.engine.transactor,
            )

        val details = pendingDetails(service, mapOf("itemIds" to "$itemId", "targetTableId" to "${table.id}", "reason" to "r"))

        assertEquals(expectedItem, details["items"])
        assertEquals("ADR_T", details["targetTable"])
        assertEquals("r", details["reason"])
        assertFalse("itemIds" in details || "targetTableId" in details)
    }

    @Test
    fun `resolvers are chained in order and an unresolvable id degrades without failing`() {
        val service =
            ApprovalRequestServiceImpl(
                listOf(
                    ApprovalDetailsResolver { it + ("a" to "1") },
                    ApprovalDetailsResolver { it + ("b" to (it["a"] + "2")) },
                    orderDetailsResolver(),
                ),
                db.seed.repository(),
                db.seed.repository(),
                db.engine.transactor,
            )

        val details = pendingDetails(service, mapOf("itemIds" to "999999", "targetTableId" to "999999"))

        assertEquals("12", details["b"])
        assertEquals("", details["items"])
        assertFalse("targetTable" in details)
    }

    private fun orderDetailsResolver() = OrderApprovalDetailsResolver(db.seed.repository(), db.seed.repository(), db.engine.transactor)
}
