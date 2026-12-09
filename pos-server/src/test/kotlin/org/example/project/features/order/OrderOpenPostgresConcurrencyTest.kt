package org.example.project.features.order

import io.ktor.http.HttpStatusCode
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.DelicateCoroutinesApi
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.GlobalScope
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.example.project.core.config.ShopConfigurationManager
import org.example.project.core.domain.dto.bill.BillDto
import org.example.project.core.domain.dto.order.OrderDto
import org.example.project.core.domain.dto.order.OrderItemDto
import org.example.project.core.domain.dto.payment.PaymentDto
import org.example.project.core.domain.dto.tse.TseSigningNoteDto
import org.example.project.core.domain.enums.rTable.TableStatus
import org.example.project.core.domain.enums.setup.TseMode
import org.example.project.core.domain.enums.tse.TseEntityType
import org.example.project.core.domain.enums.tse.TseFailureBehavior
import org.example.project.features.bill.BillServiceRig
import org.example.project.features.bill.data.service.BillNumberTracker
import org.example.project.features.bill.domain.service.SaleSigningAttempt
import org.example.project.features.bill.domain.service.SaleSigningGateway
import org.example.project.features.bill.domain.service.SaleSigningRequest
import org.example.project.features.order.domain.service.OrderItemService
import org.example.project.features.order.domain.service.OrderService
import org.example.project.features.order.domain.service.RotationAssignmentService
import org.example.project.features.printer.domain.service.PrinterService
import org.example.project.infrastructure.errors.PosException
import org.example.project.testutils.seed.TestDbScope
import org.example.project.testutils.seed.boolOrNull
import org.example.project.testutils.seed.fiscalTerminal
import org.example.project.testutils.seed.long
import org.example.project.testutils.seed.longOrNull
import org.example.project.testutils.seed.sales.orderLine
import org.example.project.testutils.seed.sales.setRotationPool
import org.example.project.testutils.seed.setRoundRobinAssignment
import org.example.project.testutils.seed.testDbApp
import org.example.project.testutils.seed.uuidOrNull
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import org.koin.core.context.GlobalContext
import java.lang.reflect.Proxy
import java.util.UUID
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.test.fail

/**
 * The order open under concurrency on real PostgreSQL with true parallel connections: two first orders on one free
 * table open exactly one session and advance the rotation once; an order racing a bill completion on the same table
 * never leaves an OPEN line on a completed session; opposite transfers do not deadlock; a transfer into a free table
 * racing a first order on it ends on one open session. The services are the real ones; only the TSE signing (nothing
 * signed) and the printer (never reached, printing is off) are stood in for.
 *
 * On TestDb (step 5 S4e): was `postgresTest` over an Exposed-created schema with hand-wired bridge services; now the
 * fresh-install baseline with the app's wiring on the native engine (`OrderServiceRig`, `BillServiceRig`,
 * `OrderItemServiceRig` with the same two stand-ins), one database per test instead of one per class.
 */
@Tag("testdb")
@DisplayName("Order open under concurrency on PostgreSQL")
class OrderOpenPostgresConcurrencyTest {
    private val deviceId = "order-open-pg-device"

    @AfterEach
    fun resetBillNumberTracker() = BillNumberTracker.clearAll()

    /** Signs nothing: every sale is DISABLED, never queued. */
    private val unsigned =
        object : SaleSigningGateway {
            override suspend fun attempt(request: SaleSigningRequest): SaleSigningAttempt = RecordingSaleSigning.UNSIGNED

            override suspend fun attempt(
                request: SaleSigningRequest,
                mode: TseMode,
                failureBehavior: TseFailureBehavior,
            ): SaleSigningAttempt = RecordingSaleSigning.UNSIGNED

            override suspend fun enqueue(
                request: SaleSigningRequest,
                attempt: SaleSigningAttempt,
            ) = error("nothing is queued")

            override fun signingNoteFor(
                entityType: TseEntityType,
                referenceId: String,
            ): TseSigningNoteDto? = null
        }

    /** Printing is off, so no call reaches the printer. */
    private val noPrinter =
        Proxy.newProxyInstance(PrinterService::class.java.classLoader, arrayOf(PrinterService::class.java)) { _, method, _ ->
            error("printer called: ${method.name}")
        } as PrinterService

    private class Rig(
        val db: TestDbScope,
        val orders: OrderService,
        val managerId: String,
        val productId: Long,
        val vat: String,
    )

    /** The shop, a manager, three waiters in the rotation pool, VAT, the fiscal till and the product; the services. */
    private fun rig(
        db: TestDbScope,
        block: Rig.() -> Unit,
    ) {
        val seed = db.seed
        // The TSE mode stays the shop's default: the sale signing is stood in for, and the till is fiscal-registered.
        seed.shop()
        val manager = seed.manager(employeeNumber = "OOP_MGR", username = "oop_mgr")
        (1..3).forEach { n -> seed.setRotationPool(seed.cashier(employeeNumber = "OOP_W$n", username = "oop_w$n").id) }
        val vat = seed.defaultVatRates().first()
        seed.fiscalTerminal(deviceId, "TERM-OOP")
        val category = seed.category("OOP_Cat")
        val productId = seed.product(category.id, "OOP_Prod", "OOP_P", "5.0000").id
        runBlocking { ShopConfigurationManager.refreshConfiguration() }
        val orders = OrderServiceRig.orderService(signing = unsigned, printer = noPrinter, config = ShopConfigurationManager)
        try {
            Rig(db, orders, manager.id.toString(), productId, vat).block()
        } finally {
            seed.setRoundRobinAssignment(false)
        }
    }

    private fun bills() =
        BillServiceRig.billService(
            mapOf(
                SaleSigningGateway::class.java to unsigned,
                PrinterService::class.java to noPrinter,
            ),
        )

    private fun itemTransfers(): OrderItemService = OrderItemServiceRig.orderItemService(signing = unsigned)

    private fun Rig.line() = OrderItemDto.CreateOrderItemRequestDto(productId = productId, unitPrice = "5.00")

    /** One OPEN line of [price] on session [sessionId]; returns its id. */
    private fun Rig.openLine(
        sessionId: Long,
        price: String = "5.00",
    ): Long = db.seed.orderLine(sessionId, productId, vat, price)

    @OptIn(DelicateCoroutinesApi::class)
    @Test
    fun `two first orders on one free table share one session`() =
        testDbApp { _, scope ->
            rig(scope) {
                val tableId = db.seed.table("OOP1").id
                val request = OrderDto.CreateOrderRequestDto(tableInfoId = 0L, tableId = tableId, orderItems = listOf(line()))

                db.seed.setRoundRobinAssignment(true)
                val (expectedOwner, cursor) =
                    runBlocking {
                        val next = checkNotNull(GlobalContext.get().get<RotationAssignmentService>().peekNext()) { "the pool is empty" }
                        val start = CompletableDeferred<Unit>()
                        val calls =
                            List(2) {
                                GlobalScope.async(Dispatchers.IO) {
                                    start.await()
                                    orders.createOrder(request, managerId, deviceId, actorCapabilities = emptySet())
                                }
                            }
                        start.complete(Unit)
                        withTimeout(60_000) { calls.awaitAll() }
                        UUID.fromString(next.employeeId) to ShopConfigurationManager.getOrderRotationCursor()
                    }

                val sessions = db.sql.rows("SELECT table_session_id, employee_id FROM table_session WHERE table_id = ?", tableId)
                assertEquals(1, sessions.size, "exactly one session opened on the table")
                val sessionId = sessions.single().long("table_session_id")
                val onTable =
                    db.sql.longs(
                        "SELECT o.table_session_id FROM t_order o JOIN table_session s ON s.table_session_id = o.table_session_id " +
                            "WHERE s.table_id = ? ORDER BY o.id",
                        tableId,
                    )
                assertEquals(listOf(sessionId, sessionId), onTable, "both orders sit on it")
                val table = db.sql.rows("SELECT table_status, current_table_session_id FROM r_table WHERE table_id = ?", tableId).single()
                assertEquals(TableStatus.OCCUPIED.name, table["table_status"])
                assertEquals(sessionId, table.longOrNull("current_table_session_id"), "the table points at the session")
                assertEquals(expectedOwner, sessions.single().uuidOrNull("employee_id"), "the session went to the first pick")
                assertEquals(expectedOwner, cursor, "the rotation advanced once")
            }
        }

    @Test
    fun `an order racing a bill completion leaves no OPEN item on a completed session`() =
        testDbApp { _, scope ->
            rig(scope) {
                db.seed.setRoundRobinAssignment(false)
                val cash = db.seed.paymentType("OOP_Cash")
                val bills = bills()
                var billed = 0

                repeat(20) { round ->
                    val tws = db.seed.tableWithSession("OOP_B$round")
                    val sessionId = tws.sessionId
                    val line = openLine(sessionId, "10.00")
                    val (bill, order) =
                        race(
                            {
                                bills.createBill(
                                    employeeId = managerId,
                                    deviceId = deviceId,
                                    request =
                                        BillDto.CreateBillRequestDto(
                                            tableSessionId = sessionId,
                                            orderItems = listOf(line),
                                            billAmount = "10.00",
                                            payments = listOf(PaymentDto.PaymentRequest(amount = "10.00", paymentTypeId = cash.id)),
                                        ),
                                )
                            },
                            {
                                orders.createOrder(
                                    OrderDto.CreateOrderRequestDto(tableInfoId = sessionId, tableId = tws.tableId, orderItems = listOf(line())),
                                    managerId,
                                    deviceId,
                                    actorCapabilities = emptySet(),
                                )
                            },
                        )
                    order.getOrThrow()
                    // The bill either completes or loses with the bill-write conflict once its retries are spent.
                    val refused = bill.exceptionOrNull()
                    if (refused == null) {
                        billed++
                    } else if (refused !is PosException || refused.httpStatus != HttpStatusCode.Conflict) {
                        fail("round $round: the bill must succeed or answer 409, got $refused", refused)
                    }
                }
                // The race is real only when bills complete: a bill that never ran would pass the check below vacuously.
                assertTrue(billed > 0, "no bill completed in 20 rounds")

                val offenders =
                    db.sql.rows(
                        "SELECT i.id, i.table_session_id FROM t_order_item i JOIN table_session s ON s.table_session_id = i.table_session_id " +
                            "WHERE i.item_status = 'OPEN' AND s.completed ORDER BY i.id",
                    )
                assertTrue(offenders.isEmpty(), "OPEN items on completed sessions (item to session): $offenders")
            }
        }

    /** Runs [a] and [b] at once on parallel connections behind a start latch and returns both outcomes. */
    @OptIn(DelicateCoroutinesApi::class)
    private fun <A, B> race(
        a: suspend () -> A,
        b: suspend () -> B,
    ): Pair<Result<A>, Result<B>> =
        runBlocking {
            val start = CompletableDeferred<Unit>()
            val first =
                GlobalScope.async(Dispatchers.IO) {
                    start.await()
                    runCatching { a() }
                }
            val second =
                GlobalScope.async(Dispatchers.IO) {
                    start.await()
                    runCatching { b() }
                }
            start.complete(Unit)
            withTimeout(60_000) { first.await() to second.await() }
        }

    /** A refusal must be a 400 (the item or session check); anything else fails the test. */
    private fun Result<*>.requireSuccessOr400(what: String) {
        val error = exceptionOrNull() ?: return
        if (error is PosException && error.httpStatus == HttpStatusCode.BadRequest) return
        fail("$what failed with something other than a 400: $error", error)
    }

    @Test
    fun `opposite transfers between two tables do not deadlock`() =
        testDbApp { _, scope ->
            rig(scope) {
                db.seed.setRoundRobinAssignment(false)
                val itemTransfers = itemTransfers()

                repeat(20) { round ->
                    val a = db.seed.tableWithSession("OOP_XA$round")
                    val b = db.seed.tableWithSession("OOP_XB$round")
                    val onA = openLine(a.sessionId)
                    val onB = openLine(b.sessionId)
                    val tableA = a.tableId
                    val tableB = b.tableId

                    val (ab, ba) =
                        race(
                            { itemTransfers.transferOrderItems(listOf(onA), managerId, deviceId, tableB, tableA, "swap") },
                            { itemTransfers.transferOrderItems(listOf(onB), managerId, deviceId, tableA, tableB, "swap") },
                        )
                    ab.requireSuccessOr400("A→B in round $round")
                    ba.requireSuccessOr400("B→A in round $round")

                    listOf(onA, onB).forEach { id ->
                        val row =
                            db.sql
                                .rows(
                                    "SELECT s.table_session_id, s.completed, t.current_table_session_id FROM t_order_item i " +
                                        "JOIN table_session s ON s.table_session_id = i.table_session_id " +
                                        "JOIN r_table t ON t.table_id = s.table_id WHERE i.id = ?",
                                    id,
                                ).single()
                        val session = row.long("table_session_id")
                        assertTrue(row.boolOrNull("completed") == false, "round $round: item $id sits on completed session $session")
                        assertEquals(session, row.longOrNull("current_table_session_id"), "round $round: item $id's session is its table's open session")
                    }
                    listOf(tableA, tableB).forEach { tableId ->
                        val open = db.sql.long("SELECT count(*) FROM table_session WHERE table_id = ? AND NOT completed", tableId)
                        assertTrue(open <= 1, "round $round: table $tableId has $open open sessions")
                    }
                }
            }
        }

    @Test
    fun `a transfer into a free table racing a first order on it`() =
        testDbApp { _, scope ->
            rig(scope) {
                db.seed.setRoundRobinAssignment(false)
                val itemTransfers = itemTransfers()

                repeat(20) { round ->
                    val source = db.seed.tableWithSession("OOP_XS$round")
                    val moved = openLine(source.sessionId)
                    val target = db.seed.table("OOP_XT$round").id
                    val request = OrderDto.CreateOrderRequestDto(tableInfoId = 0L, tableId = target, orderItems = listOf(line()))

                    val (transfer, order) =
                        race(
                            { itemTransfers.transferOrderItems(listOf(moved), managerId, deviceId, target, source.tableId, "move") },
                            { orders.createOrder(request, managerId, deviceId, actorCapabilities = emptySet()) },
                        )
                    transfer.getOrThrow()
                    order.getOrThrow()

                    val sessions = db.sql.rows("SELECT table_session_id, completed FROM table_session WHERE table_id = ?", target)
                    assertEquals(1, sessions.size, "round $round: exactly one session on the target")
                    val session = sessions.single().long("table_session_id")
                    assertTrue(sessions.single().boolOrNull("completed") == false, "round $round: the target session is open")
                    assertEquals(
                        session,
                        db.sql.long("SELECT current_table_session_id FROM r_table WHERE table_id = ?", target),
                        "round $round: the table points at it",
                    )
                    val lines = db.sql.rows("SELECT id, item_status FROM t_order_item WHERE table_session_id = ? ORDER BY id", session)
                    assertEquals(2, lines.size, "round $round: the moved and the ordered line")
                    assertTrue(lines.any { it.long("id") == moved }, "round $round: the moved line is on it")
                    assertTrue(lines.all { it["item_status"] == "OPEN" }, "round $round: both lines are OPEN")
                }
            }
        }
}
