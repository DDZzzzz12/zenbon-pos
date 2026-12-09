package org.example.project.features.order

import kotlinx.coroutines.runBlocking
import org.example.project.core.domain.enums.auth.Capability
import org.example.project.features.auth.data.TemporarySessionStore
import org.example.project.features.auth.domain.service.ApprovalRequestService
import org.example.project.features.order.domain.service.OrderItemService
import org.example.project.testutils.seed.TestDbScope
import org.example.project.testutils.seed.TestSeed
import org.example.project.testutils.seed.sales.orderLine
import org.example.project.testutils.seed.terminal
import org.example.project.testutils.seed.testDbApp
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import org.koin.core.context.GlobalContext
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.time.Instant

/**
 * A Storno a manager approved remotely must be audited as exactly that.
 *
 * A cashier without `ORDER_ITEM_CANCEL` gets a 202: the cancellation is parked, a manager approves
 * it on another device, and `DeferredActionExecutor` then runs it. The audit row it wrote said
 * `CANCEL_ORDER_ITEMS | K004 | DIRECT | approver null` (E2E-2026-09-20 round 2, R2-1) — asserting
 * the cashier acted on their own authority, the one thing the approval exists to rule out.
 * `ExceptionConverter` derived the type only from a temporary session on the device, and a remote
 * approval leaves none, so it fell through to `DIRECT`. The manual (kap-15) has always promised
 * `APPROVAL_REQUEST` with the manager's id and name.
 *
 * On TestDb (step 5 S4e): the audit row is read with plain SQL, the manager's name from `EmployeeRecord.fullName`
 * (what `Employee.fullName` returned).
 */
@Tag("testdb")
@DisplayName("Remote-approved Storno — audited as APPROVAL_REQUEST with the approving manager")
class ApprovedCancelAuditTest {
    private val deviceId = "approved-cancel-audit-device"
    private val requestId = "REQ-APPROVED-CANCEL-AUDIT"

    @AfterEach
    fun cleanUp() {
        TemporarySessionStore.removeRequest(requestId)
        TemporarySessionStore.removeDeferredAction(requestId)
    }

    /** The one CANCEL_ORDER_ITEMS audit row. */
    private fun TestDbScope.cancelAuditRow(): Map<String, Any?> =
        sql
            .rows(
                "SELECT employee_id, authorization_type, authorizing_manager_id, authorizing_manager_name " +
                    "FROM transaction_audit_log WHERE operation = 'CANCEL_ORDER_ITEMS'",
            ).single()

    @Test
    fun `a Storno executed after a manager's approval names that manager`() =
        testDbApp(
            setupData = { db ->
                val f = db.seed.fixture("ACA1")
                val manager = db.seed.manager(employeeNumber = "ACA1_MGR", username = "aca1_mgr")
                val managerId = manager.id.toString()

                // What requirePermissionOrDefer stores when it answers 202.
                TemporarySessionStore.addRequest(
                    TemporarySessionStore.PendingRequest(
                        requestId = requestId,
                        employeeId = f.cashierId,
                        deviceId = deviceId,
                        operation = "Cancel order items",
                        capabilities = setOf(Capability.ORDER_ITEM_CANCEL),
                        details = emptyMap(),
                        createdAt = Instant.fromEpochMilliseconds(System.currentTimeMillis()),
                    ),
                )
                TemporarySessionStore.addDeferredAction(
                    TemporarySessionStore.DeferredAction(
                        requestId = requestId,
                        employeeId = f.cashierId,
                        deviceId = deviceId,
                        operation = "Cancel order items",
                        actionExecutor = {
                            GlobalContext.get().get<OrderItemService>().cancelOrderItems(
                                item = f.itemIds,
                                employeeId = f.cashierId,
                                deviceId = deviceId,
                                reason = "approved cancel",
                                sourceTableId = f.tableId,
                            )
                            "cancelled"
                        },
                    ),
                )

                // The manager approves on their own device — the path ApprovalRoutes takes.
                runBlocking {
                    GlobalContext.get().get<ApprovalRequestService>().approveRequest(requestId, managerId)
                }

                val row = db.cancelAuditRow()
                assertEquals(f.cashierId, row["employee_id"], "the cashier is still the actor")
                assertEquals(
                    "APPROVAL_REQUEST",
                    row["authorization_type"],
                    "a remote approval must not be recorded as the cashier's own authority",
                )
                assertEquals(managerId, row["authorizing_manager_id"], "the approving manager is named")
                assertEquals(
                    db.seed.employeeByUsername("aca1_mgr").fullName,
                    row["authorizing_manager_name"],
                    "the name is resolved the same way a temporary session records it",
                )
            },
        ) { _, _ -> }

    @Test
    fun `a Storno by someone entitled to it stays DIRECT`() =
        testDbApp(
            setupData = { db ->
                val f = db.seed.fixture("ACA2")
                runBlocking {
                    GlobalContext.get().get<OrderItemService>().cancelOrderItems(
                        item = f.itemIds,
                        employeeId = f.cashierId,
                        deviceId = deviceId,
                        reason = "direct cancel",
                        sourceTableId = f.tableId,
                    )
                }

                val row = db.cancelAuditRow()
                assertEquals("DIRECT", row["authorization_type"])
                assertNull(row["authorizing_manager_id"])
                assertNull(row["authorizing_manager_name"])
            },
        ) { _, _ -> }

    private class Fixture(
        val itemIds: List<Long>,
        val cashierId: String,
        val tableId: Long,
    )

    /** One open 4,00 € line on a fresh table, owned by a cashier, with this device registered. */
    private fun TestSeed.fixture(tag: String): Fixture {
        val cashier = cashier(employeeNumber = "${tag}_CSH", username = "${tag.lowercase()}_csh")
        shop()
        val vats = defaultVatRates()
        val tws = tableWithSession(tag, owner = cashier.id)
        val category = category("$tag Cat")
        val product = product(category.id, "$tag Product", tag, "4.0000")
        terminal(deviceId, "TERM-$tag")
        val itemIds = listOf(orderLine(tws.sessionId, product.id, vats.first(), "4.00"))
        return Fixture(itemIds, cashier.id.toString(), tws.tableId)
    }
}
