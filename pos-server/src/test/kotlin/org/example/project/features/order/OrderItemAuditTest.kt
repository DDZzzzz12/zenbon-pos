package org.example.project.features.order

import kotlinx.coroutines.runBlocking
import org.example.project.features.order.domain.service.OrderItemService
import org.example.project.testutils.seed.TestDbScope
import org.example.project.testutils.seed.TestSeed
import org.example.project.testutils.seed.sales.orderLine
import org.example.project.testutils.seed.terminal
import org.example.project.testutils.seed.testDbApp
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import org.koin.core.context.GlobalContext
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * Cancelling and transferring ordered items must leave an audit row.
 *
 * `ExceptionConverter.shouldAuditOperation` has listed `CANCEL_ORDER_ITEMS` and
 * `TRANSFER_ORDER_ITEMS` among the critical operations since it was written, and
 * `OrderItemRoutes` documents that "the cancellation is recorded on the TSE and in the audit
 * trail" — but nothing in `features/order` ever called the wrapper that consults that list, so a
 * Storno, the most audit-worthy till operation there is, left `transaction_audit_log` untouched.
 * Found by the 2026-09-20 E2E run: a full session of ordering, cancelling and approving moved the
 * table by zero rows.
 *
 * The `operation` string at `OrderItemRoutes.kt:166` is the *approval-request* name passed to
 * `requirePermissionOrDefer`, not an audit write — easy to mistake for one.
 *
 * On TestDb (step 5 S4e): the audit rows are read with plain SQL.
 */
@Tag("testdb")
@DisplayName("Order-item cancel and transfer are audited")
class OrderItemAuditTest {
    private val deviceId = "order-audit-device"

    private fun TestDbScope.auditEmployees(operation: String): List<String?> =
        sql.strings("SELECT employee_id FROM transaction_audit_log WHERE operation = ? ORDER BY id", operation)

    @Test
    fun `cancelling ordered items writes a CANCEL_ORDER_ITEMS audit row`() =
        testDbApp(
            setupData = { db ->
                val f = db.seed.fixture("OAUD1")
                runBlocking {
                    GlobalContext.get().get<OrderItemService>().cancelOrderItems(
                        item = f.itemIds,
                        employeeId = f.employeeId,
                        deviceId = deviceId,
                        reason = "audit test",
                        sourceTableId = f.tableId,
                    )
                }

                val rows = db.auditEmployees("CANCEL_ORDER_ITEMS")
                assertTrue(
                    rows.isNotEmpty(),
                    "a Storno must leave an audit row — the route's KDoc promises one",
                )
                assertEquals(
                    f.employeeId,
                    rows.single(),
                    "the audit row names the employee who cancelled",
                )
            },
        ) { _, _ -> }

    @Test
    fun `transferring ordered items writes a TRANSFER_ORDER_ITEMS audit row`() =
        testDbApp(
            setupData = { db ->
                val f = db.seed.fixture("OAUD2")
                val target = db.seed.table("OAUD2T")
                runBlocking {
                    GlobalContext.get().get<OrderItemService>().transferOrderItems(
                        item = f.itemIds,
                        employeeId = f.employeeId,
                        deviceId = deviceId,
                        targetTableId = target.id,
                        currentTableId = f.tableId,
                    )
                }

                assertTrue(db.auditEmployees("TRANSFER_ORDER_ITEMS").isNotEmpty(), "an item transfer must leave an audit row")
            },
        ) { _, _ -> }

    private class Fixture(
        val itemIds: List<Long>,
        val employeeId: String,
        val tableId: Long,
    )

    /** One open 4,00 € line on a fresh table, owned by a manager, with this device registered. */
    private fun TestSeed.fixture(tag: String): Fixture {
        val manager = manager(employeeNumber = "${tag}_MGR", username = "${tag.lowercase()}_mgr")
        shop()
        val vats = defaultVatRates()
        val tws = tableWithSession(tag, owner = manager.id)
        val category = category("$tag Cat")
        val product = product(category.id, "$tag Product", tag, "4.0000")
        terminal(deviceId, "TERM-$tag")
        val itemIds = listOf(orderLine(tws.sessionId, product.id, vats.first(), "4.00"))
        return Fixture(itemIds, manager.id.toString(), tws.tableId)
    }
}
