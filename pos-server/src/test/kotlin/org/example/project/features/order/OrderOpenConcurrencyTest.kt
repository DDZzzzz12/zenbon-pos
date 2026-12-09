package org.example.project.features.order

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.runBlocking
import org.example.project.core.config.ShopConfigurationManager
import org.example.project.core.domain.dto.bill.BillDto
import org.example.project.core.domain.dto.order.OrderDto
import org.example.project.core.domain.dto.order.OrderItemDto
import org.example.project.core.domain.dto.payment.PaymentDto
import org.example.project.core.domain.enums.rTable.TableStatus
import org.example.project.core.domain.enums.setup.TseMode
import org.example.project.features.bill.domain.service.BillService
import org.example.project.features.order.domain.service.RotationAssignmentService
import org.example.project.testutils.seed.fiscalTerminal
import org.example.project.testutils.seed.long
import org.example.project.testutils.seed.longOrNull
import org.example.project.testutils.seed.sales.orderLine
import org.example.project.testutils.seed.sales.setRotationPool
import org.example.project.testutils.seed.setRoundRobinAssignment
import org.example.project.testutils.seed.setTseMode
import org.example.project.testutils.seed.testDbApp
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import org.koin.core.context.GlobalContext
import java.util.UUID
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * The order open under concurrency: two first orders on one free table open exactly one session, both sit on it and
 * the rotation advances once; an order racing a bill completion on the same table never leaves an OPEN line on a
 * completed session.
 *
 * Written for H2 (one connection for the suite; the Postgres twin is `OrderOpenPostgresConcurrencyTest`). On TestDb
 * (step 5 S4e) it runs on the embedded Postgres with the app's own wiring, so both calls really hold their own
 * connections; the assertions are unchanged.
 */
@Tag("testdb")
@DisplayName("Order open under concurrency")
class OrderOpenConcurrencyTest {
    private val deviceId = "order-open-concurrency-device"

    private fun line(productId: Long) = OrderItemDto.CreateOrderItemRequestDto(productId = productId, unitPrice = "5.00")

    @Test
    fun `two first orders on one free table share one session`() =
        testDbApp(
            setupData = { db ->
                val seed = db.seed
                seed.setTseMode(TseMode.DISABLED)
                val manager = seed.manager(employeeNumber = "OOC_MGR", username = "ooc_mgr")
                (1..3).forEach { n ->
                    val waiter = seed.cashier(employeeNumber = "OOC_W$n", username = "ooc_w$n")
                    seed.setRotationPool(waiter.id)
                }
                seed.defaultVatRates()
                seed.fiscalTerminal(deviceId, "TERM-OOC")
                val category = seed.category("OOC_Cat")
                val product = seed.product(category.id, "OOC_Prod", "OOC_P", "5.0000")
                val tableId = seed.table("OOC1").id
                val service = OrderServiceRig.orderService(signing = RecordingSaleSigning(GlobalContext.get().get()))
                val request = OrderDto.CreateOrderRequestDto(tableInfoId = 0L, tableId = tableId, orderItems = listOf(line(product.id)))

                seed.setRoundRobinAssignment(true)
                val (expectedOwner, cursor) =
                    try {
                        runBlocking {
                            val next = checkNotNull(GlobalContext.get().get<RotationAssignmentService>().peekNext()) { "the pool is empty" }
                            coroutineScope {
                                // Both start together, so the two first orders really overlap.
                                val start = CompletableDeferred<Unit>()
                                val calls =
                                    List(2) {
                                        async(Dispatchers.IO) {
                                            start.await()
                                            service.createOrder(request, manager.id.toString(), deviceId, actorCapabilities = emptySet())
                                        }
                                    }
                                start.complete(Unit)
                                calls.awaitAll()
                            }
                            UUID.fromString(next.employeeId) to ShopConfigurationManager.getOrderRotationCursor()
                        }
                    } finally {
                        seed.setRoundRobinAssignment(false)
                    }

                val sessions = db.sql.rows("SELECT table_session_id, employee_id FROM table_session WHERE table_id = ?", tableId)
                assertEquals(1, sessions.size, "exactly one session opened on the table")
                val sessionId = sessions.single().long("table_session_id")
                assertEquals(listOf(sessionId, sessionId), db.sql.longs("SELECT table_session_id FROM t_order ORDER BY id"), "both orders sit on it")
                val table = db.sql.rows("SELECT table_status, current_table_session_id FROM r_table WHERE table_id = ?", tableId).single()
                assertEquals(TableStatus.OCCUPIED.name, table["table_status"])
                assertEquals(sessionId, table.longOrNull("current_table_session_id"), "the table points at the session")
                assertEquals(expectedOwner.toString(), sessions.single()["employee_id"]?.toString(), "the session went to the first pick")
                assertEquals(expectedOwner, cursor, "the rotation advanced once")
            },
        ) { _, _ -> }

    @Test
    fun `an order racing a bill completion leaves no OPEN item on a completed session`() =
        testDbApp(
            setupData = { db ->
                val seed = db.seed
                seed.setTseMode(TseMode.DISABLED)
                val manager = seed.manager(employeeNumber = "OOB_MGR", username = "oob_mgr")
                val category = seed.category("OOB_Cat")
                val product = seed.product(category.id, "OOB_Prod", "OOB_P", "5.0000")
                val vat = seed.defaultVatRates().first()
                val cash = seed.paymentType("OOB_Cash")
                seed.fiscalTerminal(deviceId, "TERM-OOB")
                val orders = OrderServiceRig.orderService(signing = RecordingSaleSigning(GlobalContext.get().get()))
                val bills = GlobalContext.get().get<BillService>()
                val employeeId = manager.id.toString()

                runBlocking {
                    repeat(20) { round ->
                        val tws = seed.tableWithSession("OOB_$round")
                        val sessionId = tws.sessionId
                        val billed = seed.orderLine(sessionId, product.id, vat, "10.00")
                        coroutineScope {
                            // Both start together, so the bill and the order really overlap.
                            val start = CompletableDeferred<Unit>()
                            val bill =
                                async(Dispatchers.IO) {
                                    start.await()
                                    runCatching {
                                        bills.createBill(
                                            employeeId = employeeId,
                                            deviceId = deviceId,
                                            request =
                                                BillDto.CreateBillRequestDto(
                                                    tableSessionId = sessionId,
                                                    orderItems = listOf(billed),
                                                    billAmount = "10.00",
                                                    payments = listOf(PaymentDto.PaymentRequest(amount = "10.00", paymentTypeId = cash.id)),
                                                ),
                                        )
                                    }
                                }
                            val order =
                                async(Dispatchers.IO) {
                                    start.await()
                                    runCatching {
                                        orders.createOrder(
                                            OrderDto.CreateOrderRequestDto(
                                                tableInfoId = sessionId,
                                                tableId = tws.tableId,
                                                orderItems = listOf(line(product.id)),
                                            ),
                                            employeeId,
                                            deviceId,
                                            actorCapabilities = emptySet(),
                                        )
                                    }
                                }
                            start.complete(Unit)
                            awaitAll(bill, order)
                        }
                    }
                }

                val offenders =
                    db.sql.rows(
                        "SELECT i.id, i.table_session_id FROM t_order_item i JOIN table_session s ON s.table_session_id = i.table_session_id " +
                            "WHERE i.item_status = 'OPEN' AND s.completed ORDER BY i.id",
                    )
                assertTrue(offenders.isEmpty(), "OPEN items on completed sessions (item to session): $offenders")
                assertEquals(20L, db.sql.long("SELECT count(*) FROM t_order"), "every order committed")
            },
        ) { _, _ -> }
}
