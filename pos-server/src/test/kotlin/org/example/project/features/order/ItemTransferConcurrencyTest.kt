package org.example.project.features.order

import io.ktor.http.HttpStatusCode
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.example.project.core.domain.dto.bill.BillDto
import org.example.project.core.domain.dto.order.OrderDto
import org.example.project.core.domain.dto.order.OrderItemDto
import org.example.project.core.domain.dto.payment.PaymentDto
import org.example.project.core.domain.enums.order.ItemStatus
import org.example.project.core.domain.enums.setup.TseMode
import org.example.project.features.bill.data.service.BillNumberTracker
import org.example.project.features.bill.domain.service.BillService
import org.example.project.features.order.domain.service.OrderItemService
import org.example.project.infrastructure.errors.PosException
import org.example.project.testutils.seed.TestDbScope
import org.example.project.testutils.seed.bool
import org.example.project.testutils.seed.fiscalTerminal
import org.example.project.testutils.seed.long
import org.example.project.testutils.seed.longOrNull
import org.example.project.testutils.seed.orderItemInSession
import org.example.project.testutils.seed.setTseMode
import org.example.project.testutils.seed.testDbApp
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import org.koin.core.context.GlobalContext
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.test.fail

/**
 * The item transfer under concurrency (the twins of the first two cases are in `OrderOpenPostgresConcurrencyTest`).
 * Each case runs 20 rounds; in each round both calls start together behind a latch. Opposite transfers between two
 * tables both finish (or one is refused with 400) and leave every line on an open session; a transfer into a free
 * table racing a first order on it opens one session that holds both; a transfer racing a bill on the source never
 * moves a billed line and never leaves an OPEN line on a completed session.
 *
 * Originally written for H2; on TestDb (step 5 S4e) the two calls hold real parallel Postgres connections. Assertions unchanged.
 */
@Tag("testdb")
@DisplayName("Item transfer under concurrency")
class ItemTransferConcurrencyTest {
    private val deviceId = "item-transfer-concurrency-device"
    private val rounds = 20

    @AfterEach
    fun resetBillNumberTracker() = BillNumberTracker.clearAll()

    private fun transfers() = GlobalContext.get().get<OrderItemService>()

    /** Runs [a] and [b] at once behind a start latch and returns both outcomes. */
    private fun <A, B> race(
        a: suspend () -> A,
        b: suspend () -> B,
    ): Pair<Result<A>, Result<B>> =
        runBlocking {
            withTimeout(60_000) {
                coroutineScope {
                    val start = CompletableDeferred<Unit>()
                    val first =
                        async(Dispatchers.IO) {
                            start.await()
                            runCatching { a() }
                        }
                    val second =
                        async(Dispatchers.IO) {
                            start.await()
                            runCatching { b() }
                        }
                    start.complete(Unit)
                    awaitAll(first, second)
                    first.await() to second.await()
                }
            }
        }

    /** A refusal must be a 400 (the item or session check); anything else fails the test. */
    private fun Result<*>.requireSuccessOr400(what: String) {
        val error = exceptionOrNull() ?: return
        if (error is PosException && error.httpStatus == HttpStatusCode.BadRequest) return
        fail("$what failed with something other than a 400: $error", error)
    }

    /** (session id, completed, the session's table's current session id) of line [itemId]. */
    private fun TestDbScope.placeOf(itemId: Long): Triple<Long, Boolean, Long?> =
        sql
            .rows(
                "SELECT s.table_session_id, s.completed, t.current_table_session_id FROM t_order_item i " +
                    "JOIN table_session s ON s.table_session_id = i.table_session_id JOIN r_table t ON t.table_id = s.table_id WHERE i.id = ?",
                itemId,
            ).single()
            .let { Triple(it.long("table_session_id"), it.bool("completed"), it.longOrNull("current_table_session_id")) }

    private fun TestDbScope.openOnCompleted(): List<Map<String, Any?>> =
        sql.rows(
            "SELECT i.id, i.table_session_id FROM t_order_item i JOIN table_session s ON s.table_session_id = i.table_session_id " +
                "WHERE i.item_status = 'OPEN' AND s.completed ORDER BY i.id",
        )

    @Test
    fun `opposite transfers between two tables do not deadlock`() =
        testDbApp(
            setupData = { db ->
                db.seed.setTseMode(TseMode.DISABLED)
                val manager = db.seed.manager(employeeNumber = "ITC_MGR", username = "itc_mgr")
                val employeeId = manager.id.toString()
                val service = transfers()

                repeat(rounds) { round ->
                    val a = db.seed.tableWithSession("ITC_A$round")
                    val b = db.seed.tableWithSession("ITC_B$round")
                    val onA = db.seed.orderItemInSession(a.sessionId, ItemStatus.OPEN)
                    val onB = db.seed.orderItemInSession(b.sessionId, ItemStatus.OPEN)
                    val tableA = a.tableId
                    val tableB = b.tableId

                    val (ab, ba) =
                        race(
                            { service.transferOrderItems(listOf(onA), employeeId, deviceId, tableB, tableA, "swap") },
                            { service.transferOrderItems(listOf(onB), employeeId, deviceId, tableA, tableB, "swap") },
                        )
                    ab.requireSuccessOr400("A→B in round $round")
                    ba.requireSuccessOr400("B→A in round $round")

                    listOf(onA, onB).forEach { id ->
                        val (session, completed, current) = db.placeOf(id)
                        assertTrue(!completed, "round $round: item $id sits on completed session $session")
                        assertEquals(session, current, "round $round: item $id's session is its table's open session")
                    }
                    listOf(tableA, tableB).forEach { tableId ->
                        val open = db.sql.long("SELECT count(*) FROM table_session WHERE table_id = ? AND NOT completed", tableId)
                        assertTrue(open <= 1, "round $round: table $tableId has $open open sessions")
                    }
                }
            },
        ) { _, _ -> }

    @Test
    fun `a transfer into a free table racing a first order on it`() =
        testDbApp(
            setupData = { db ->
                db.seed.setTseMode(TseMode.DISABLED)
                val manager = db.seed.manager(employeeNumber = "ITF_MGR", username = "itf_mgr")
                val employeeId = manager.id.toString()
                db.seed.defaultVatRates()
                db.seed.fiscalTerminal(deviceId, "TERM-ITF")
                val category = db.seed.category("ITF_Cat")
                val product = db.seed.product(category.id, "ITF_Prod", "ITF_P", "5.0000")
                val orders = OrderServiceRig.orderService(signing = RecordingSaleSigning(GlobalContext.get().get()))
                val service = transfers()

                repeat(rounds) { round ->
                    val source = db.seed.tableWithSession("ITF_S$round")
                    val moved = db.seed.orderItemInSession(source.sessionId, ItemStatus.OPEN)
                    val target = db.seed.table("ITF_T$round").id
                    val request =
                        OrderDto.CreateOrderRequestDto(
                            tableInfoId = 0L,
                            tableId = target,
                            orderItems = listOf(OrderItemDto.CreateOrderItemRequestDto(productId = product.id, unitPrice = "5.00")),
                        )

                    val (transfer, order) =
                        race(
                            { service.transferOrderItems(listOf(moved), employeeId, deviceId, target, source.tableId, "move") },
                            { orders.createOrder(request, employeeId, deviceId, actorCapabilities = emptySet()) },
                        )
                    transfer.getOrThrow()
                    order.getOrThrow()

                    val sessions = db.sql.rows("SELECT table_session_id, completed FROM table_session WHERE table_id = ?", target)
                    assertEquals(1, sessions.size, "round $round: exactly one session on the target")
                    val session = sessions.single().long("table_session_id")
                    assertTrue(!sessions.single().bool("completed"), "round $round: the target session is open")
                    assertEquals(
                        session,
                        db.sql.long("SELECT current_table_session_id FROM r_table WHERE table_id = ?", target),
                        "round $round: the table points at it",
                    )
                    val lines = db.sql.rows("SELECT id, item_status FROM t_order_item WHERE table_session_id = ? ORDER BY id", session)
                    assertEquals(2, lines.size, "round $round: the moved and the ordered line")
                    assertTrue(lines.any { it.long("id") == moved }, "round $round: the moved line is on it")
                    assertTrue(lines.all { it["item_status"] == ItemStatus.OPEN.name }, "round $round: both lines are OPEN")
                }
            },
        ) { _, _ -> }

    @Test
    fun `a transfer racing a bill on the source`() =
        testDbApp(
            setupData = { db ->
                db.seed.setTseMode(TseMode.DISABLED)
                val manager = db.seed.manager(employeeNumber = "ITB_MGR", username = "itb_mgr")
                val employeeId = manager.id.toString()
                val cash = db.seed.paymentType("ITB_Cash")
                db.seed.fiscalTerminal(deviceId, "TERM-ITB")
                val bills = GlobalContext.get().get<BillService>()
                val service = transfers()

                repeat(rounds) { round ->
                    val source = db.seed.tableWithSession("ITB_S$round")
                    val line = db.seed.orderItemInSession(source.sessionId, ItemStatus.OPEN)
                    val target = db.seed.table("ITB_T$round").id
                    val sessionId = source.sessionId

                    val (transfer, bill) =
                        race(
                            { service.transferOrderItems(listOf(line), employeeId, deviceId, target, source.tableId, "move") },
                            {
                                bills.createBill(
                                    employeeId = employeeId,
                                    deviceId = deviceId,
                                    request =
                                        BillDto.CreateBillRequestDto(
                                            tableSessionId = sessionId,
                                            orderItems = listOf(line),
                                            billAmount = "5.00",
                                            payments = listOf(PaymentDto.PaymentRequest(amount = "5.00", paymentTypeId = cash.id)),
                                        ),
                                )
                            },
                        )
                    transfer.requireSuccessOr400("the transfer in round $round")

                    transfer.getOrNull()?.processedItemIds?.forEach { moved ->
                        val movedItem = db.sql.rows("SELECT bill_id, item_status FROM t_order_item WHERE id = ?", moved).single()
                        assertNull(movedItem["bill_id"], "round $round: moved item $moved was billed")
                        assertEquals(ItemStatus.OPEN.name, movedItem["item_status"], "round $round: moved item $moved is OPEN")
                    }
                    if (transfer.isFailure) {
                        assertTrue(bill.isSuccess, "round $round: one of the two must win: ${bill.exceptionOrNull()}")
                        assertEquals(
                            sessionId,
                            db.sql.long("SELECT table_session_id FROM t_order_item WHERE id = ?", line),
                            "round $round: a refused transfer moved nothing",
                        )
                    }
                    val offenders = db.openOnCompleted()
                    assertTrue(offenders.isEmpty(), "round $round: OPEN items on completed sessions (item to session): $offenders")
                }
            },
        ) { _, _ -> }
}
