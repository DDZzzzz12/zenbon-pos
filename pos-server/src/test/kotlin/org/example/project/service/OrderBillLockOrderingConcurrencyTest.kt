package org.example.project.service

import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.runBlocking
import org.example.project.core.domain.dto.bill.BillDto
import org.example.project.core.domain.dto.order.OrderDto
import org.example.project.core.domain.dto.order.OrderItemDto
import org.example.project.core.domain.dto.payment.PaymentDto
import org.example.project.core.domain.enums.order.ItemStatus
import org.example.project.features.bill.domain.service.BillService
import org.example.project.features.order.domain.service.OrderService
import org.example.project.testutils.seed.terminal
import org.example.project.testutils.seed.testDbApp
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import org.koin.core.context.GlobalContext
import kotlin.test.assertTrue

/**
 * Concurrency regression for the project-wide TABLE-before-SESSION lock order.
 *
 * The residual race this pins: `OrderServiceImpl.createOrder` (tableId path) and
 * `BillServiceImpl.createBill`/`completeSession` used to share no common lock — the
 * order path locked only the table row, the bill path only the session row — so a
 * bill could complete a session on its snapshot while an order attached fresh OPEN
 * items to that same session, leaving the corrupt "completed session with OPEN
 * items" state.
 *
 * Both paths now acquire the TABLE row lock before the SESSION row lock, so they
 * serialize on the table row. This test fires `createBill` (which completes the
 * session) and `createOrder` (which attaches a new OPEN item via the tableId path)
 * concurrently over many independent tables and asserts the invariant that no
 * completed session is ever left holding an OPEN item — whichever way each pair
 * interleaves. Reaching the assertions also demonstrates the consistent lock order
 * does not deadlock (a genuine AB/BA inversion would hang / time out).
 *
 * Runs entirely inside `setupData` (the Koin/DB-bound thread), like
 * [org.example.project.core.websocket.OpenAmountBroadcastTest]. On TestDb (real Postgres since step 5 S4l) the
 * `r_table` row lock serializes the two paths.
 */
@Tag("testdb")
class OrderBillLockOrderingConcurrencyTest {
    private val deviceId = "lock-order-test-device"

    @Test
    fun `concurrent bill-completion and order-creation never leave a completed session with open items`() =
        testDbApp(
            setupData = { db ->
                val manager = db.seed.manager(employeeNumber = "LO_MGR", username = "lo_mgr")
                val category = db.seed.category(name = "LO_Cat")
                val product = db.seed.product(category.id, name = "LO_Prod", productNumber = "LO_P", price = "5.0000")
                val vat = db.seed.defaultVatRates().first()
                val cash = db.seed.paymentType(name = "LO_Cash")
                db.seed.terminal(deviceId = deviceId, clientId = "LO-CLIENT")

                val orderService = GlobalContext.get().get<OrderService>()
                val billService = GlobalContext.get().get<BillService>()
                val employeeId = manager.id.toString()

                val rounds = 12

                runBlocking {
                    repeat(rounds) { round ->
                        // Fresh table + active session, seeded with one OPEN item to bill.
                        val tws = db.seed.tableWithSession(tableNumber = "LO_$round")
                        val sessionId = tws.sessionId
                        val tableId = tws.tableId
                        val billItemId = db.seed.orderItem(sessionId, product.id, "10.00", vat, ItemStatus.OPEN)

                        // Bill the single OPEN item (would complete the session) while an order
                        // attaches a NEW OPEN item to the same table's active session.
                        coroutineScope {
                            val billTask =
                                async {
                                    runCatching {
                                        billService.createBill(
                                            employeeId = employeeId,
                                            deviceId = deviceId,
                                            request =
                                                BillDto.CreateBillRequestDto(
                                                    tableSessionId = sessionId,
                                                    orderItems = listOf(billItemId),
                                                    billAmount = "10.00",
                                                    payments =
                                                        listOf(
                                                            PaymentDto.PaymentRequest(amount = "10.00", paymentTypeId = cash.id),
                                                        ),
                                                ),
                                        )
                                    }
                                }
                            val orderTask =
                                async {
                                    runCatching {
                                        orderService.createOrder(
                                            request =
                                                OrderDto.CreateOrderRequestDto(
                                                    tableInfoId = sessionId,
                                                    tableId = tableId,
                                                    orderItems =
                                                        listOf(
                                                            OrderItemDto.CreateOrderItemRequestDto(
                                                                productId = product.id,
                                                                unitPrice = "5.00",
                                                                quantity = 1,
                                                            ),
                                                        ),
                                                ),
                                            employeeId = employeeId,
                                            deviceId = deviceId,
                                            actorCapabilities = emptySet(),
                                        )
                                    }
                                }
                            awaitAll(billTask, orderTask)
                        }
                    }
                }

                // INVARIANT: no completed session may retain an OPEN order item. This is the
                // exact corruption the lock-order fix prevents; it must hold no matter how any
                // round's bill/order pair interleaved.
                val offenders =
                    db.sql
                        .rows(
                            "SELECT i.id, i.table_session_id FROM t_order_item i JOIN table_session s ON s.table_session_id = i.table_session_id " +
                                "WHERE i.item_status = ? AND s.completed = true ORDER BY i.id",
                            ItemStatus.OPEN,
                        ).map { it["id"] to it["table_session_id"] }
                assertTrue(
                    offenders.isEmpty(),
                    "Found OPEN items on completed sessions (itemId to sessionId): $offenders",
                )
            },
        ) { _, _ -> }
}
