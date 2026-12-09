package org.example.project.features.bill

import io.ktor.http.HttpStatusCode
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.DelicateCoroutinesApi
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.GlobalScope
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.example.project.core.domain.dto.bill.BillDto
import org.example.project.core.domain.dto.order.OrderDto
import org.example.project.core.domain.dto.order.OrderItemDto
import org.example.project.core.domain.dto.payment.PaymentDto
import org.example.project.core.domain.dto.voucher.VoucherDto
import org.example.project.core.domain.enums.bill.PaymentStatus
import org.example.project.core.domain.enums.order.ItemStatus
import org.example.project.core.domain.enums.rTable.TableStatus
import org.example.project.core.domain.models.setup.VoucherSourceType
import org.example.project.core.error.PosErrorCode
import org.example.project.db.DatabaseEngine
import org.example.project.features.bill.domain.service.BillService
import org.example.project.features.order.domain.service.OrderService
import org.example.project.features.voucher.domain.models.NewVoucher
import org.example.project.features.voucher.domain.repository.VoucherRepository
import org.example.project.infrastructure.errors.PosException
import org.example.project.money.Decimal
import org.example.project.testutils.seed.TestDbScope
import org.example.project.testutils.seed.bool
import org.example.project.testutils.seed.decimal
import org.example.project.testutils.seed.longOrNull
import org.example.project.testutils.seed.sales.orderLine
import java.math.BigDecimal
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.test.fail

/**
 * Bill settlement races, shared by [BillSettleConcurrencyTest], [StornoConcurrencyTest] and
 * [BillSettlePostgresConcurrencyTest]. Each round seeds fresh tables on [db], then starts its callers at once on
 * parallel connections behind a start latch.
 *
 * On TestDb (step 5 S4e): seeded through the repositories (the counter row reset through the engine's driver, a
 * state no repository produces), read with plain SQL. Every caller now runs on real Postgres connections.
 *
 * @param billerId the employee who bills (a manager: billing anyone's session is allowed)
 * @param deviceId a fiscal-registered till
 */
class BillSettleRaces(
    private val db: TestDbScope,
    private val bills: BillService,
    private val orders: OrderService,
    private val billerId: String,
    private val deviceId: String,
    private val cashTypeId: Long,
    private val productId: Long,
) {
    private val seed get() = db.seed
    private val vatId: String = db.sql.string("SELECT id FROM vat ORDER BY id LIMIT 1")!!

    /** One 10.00 line on session [sessionId] with [status]; returns its id. */
    private fun openLine(
        sessionId: Long,
        status: ItemStatus = ItemStatus.OPEN,
    ): Long = seed.orderLine(sessionId, productId, vatId, "10.00", status = status)

    private fun sale(
        sessionId: Long,
        items: List<Long>,
    ) = BillDto.CreateBillRequestDto(
        tableSessionId = sessionId,
        orderItems = items,
        billAmount = "${10 * items.size}.00",
        payments = listOf(PaymentDto.PaymentRequest(amount = "${10 * items.size}.00", paymentTypeId = cashTypeId)),
    )

    private suspend fun bill(
        sessionId: Long,
        items: List<Long>,
    ) = bills.createBill(employeeId = billerId, deviceId = deviceId, request = sale(sessionId, items))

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
            withTimeout(RACE_TIMEOUT_MS) { awaitAll(first, second) }
            first.await() to second.await()
        }

    /** The counter part of a bill number (`RE-yyMMdd-N` → N). */
    private fun counterOf(number: String): Long = number.substringAfterLast('-').toLong()

    /**
     * Two bills of the same two lines: per round one bill, one 409, both lines PAID by the bill that won, and over
     * the rounds the winners' numbers are contiguous (a loser's drawn number rolls back with it).
     */
    fun twoBillsOnTheSameItems(rounds: Int = ROUNDS) {
        val numbers =
            (1..rounds).map { round ->
                val sessionId = seed.tableWithSession("BSR_S$round").sessionId
                val items = listOf(openLine(sessionId), openLine(sessionId))

                val (a, b) = race({ bill(sessionId, items) }, { bill(sessionId, items) })

                val outcomes = listOf(a, b)
                val won = outcomes.mapNotNull { it.getOrNull() }
                assertEquals(1, won.size, "round $round: exactly one bill; got ${outcomes.map { it.exceptionOrNull() }}")
                val refused = outcomes.mapNotNull { it.exceptionOrNull() }.single()
                if (refused !is PosException || refused.httpStatus != HttpStatusCode.Conflict) {
                    fail("round $round: the loser must be a 409, got $refused", refused)
                }
                val winner = won.single()
                items.forEach { id ->
                    val item = db.sql.rows("SELECT item_status, bill_id FROM t_order_item WHERE id = ?", id).single()
                    assertEquals(ItemStatus.PAID.name, item["item_status"], "round $round: line $id is PAID")
                    assertEquals(winner.billId, item.longOrNull("bill_id"), "round $round: line $id is PAID once, by the winner")
                }
                winner.billNumber
            }
        val counters = numbers.map(::counterOf)
        assertEquals((counters.first() until counters.first() + rounds).toList(), counters, "the winners' numbers are contiguous: $numbers")
    }

    /** A bill completing a session races an order on its table: no round leaves an OPEN line on a completed session. */
    fun aBillRacingAnOrderOnTheTable(rounds: Int = ROUNDS) {
        repeat(rounds) { round ->
            val tws = seed.tableWithSession("BSR_O$round")
            val sessionId = tws.sessionId
            val billed = openLine(sessionId)
            val order =
                OrderDto.CreateOrderRequestDto(
                    tableInfoId = sessionId,
                    tableId = tws.tableId,
                    orderItems = listOf(OrderItemDto.CreateOrderItemRequestDto(productId = productId, unitPrice = "5.00")),
                )

            val (bill, ordered) =
                race(
                    { bill(sessionId, listOf(billed)) },
                    { orders.createOrder(order, billerId, deviceId, actorCapabilities = emptySet()) },
                )
            bill.getOrThrow()
            ordered.getOrThrow()
        }

        val offenders =
            db.sql.rows(
                "SELECT i.id, i.table_session_id FROM t_order_item i JOIN table_session s ON s.table_session_id = i.table_session_id " +
                    "WHERE i.item_status = 'OPEN' AND s.completed ORDER BY i.id",
            )
        assertTrue(offenders.isEmpty(), "OPEN lines on completed sessions (line to session): $offenders")
    }

    /**
     * Two REPEATABLE_READ bills, on two tables, are the first of a month (its counter row is missing): both succeed
     * with consecutive numbers. The row is seeded before either bill's snapshot (`prepareBill` →
     * `BillNumberAllocator.ensureSeeded`); seeded inline on both snapshots, the second insert met the period's unique
     * key and answered 409 `BILL_NUMBER_COLLISION`.
     */
    fun twoFirstBillsOfAMonth(rounds: Int = ROUNDS) {
        repeat(rounds) { round ->
            seed.write { seed.repository<DatabaseEngine>().driver.execute(null, "DELETE FROM bill_number_sequence", 0) }
            val left = seed.tableWithSession("BSR_ML$round").sessionId
            val right = seed.tableWithSession("BSR_MR$round").sessionId
            val leftItems = listOf(openLine(left))
            val rightItems = listOf(openLine(right))

            val (a, b) = race({ bill(left, leftItems) }, { bill(right, rightItems) })

            val created = listOf(a, b).map { outcome -> outcome.getOrElse { fail("round $round: both first bills of the month succeed, got $it", it) } }
            val counters = created.map { counterOf(it.billNumber) }.sorted()
            assertEquals(counters.first() + 1, counters.last(), "round $round: consecutive numbers ${created.map { it.billNumber }}")
        }
    }

    /**
     * Two Stornos of one bill, re-opening its session ([restoreSession]) or not: per round exactly one reverse bill,
     * the other caller a 409 `BILL_ALREADY_DELETED`; both payments refunded once, by the winner; the voucher's balance
     * restored once (50.00 again after a 10.00 redemption). Re-opening, the billed lines are handed back once and the
     * session is open again (not completed, no end time) on its table, OCCUPIED; without, no line is handed back and
     * the session stays completed.
     */
    fun twoStornosOfOneBill(
        rounds: Int = ROUNDS,
        restoreSession: Boolean = true,
    ) {
        // Distinct names per variant: a run may race both variants on one database.
        val tag = if (restoreSession) "R" else "P"
        val voucherTypeId = seed.paymentType("BSR_Voucher$tag", isCash = false, isVoucher = true).id
        repeat(rounds) { round ->
            val voucherNumber = "BSR-V$tag$round"
            val voucherId = voucher(voucherNumber, soldAt = "BSR_SV$tag$round")
            val tws = seed.tableWithSession("BSR_ST$tag$round")
            val sessionId = tws.sessionId
            val items = orderedLines(sessionId, tws.tableId)
            val sale =
                BillDto.CreateBillRequestDto(
                    tableSessionId = sessionId,
                    orderItems = items,
                    billAmount = "20.00",
                    payments =
                        listOf(
                            PaymentDto.PaymentRequest(amount = "10.00", paymentTypeId = cashTypeId),
                            PaymentDto.PaymentRequest(amount = "10.00", paymentTypeId = voucherTypeId),
                        ),
                    voucherRedeem = listOf(VoucherDto.RedeemVoucherRequestDto(voucherNumber, "10.00", VoucherSourceType.INTERNAL)),
                )
            val billId = runBlocking { bills.createBill(employeeId = billerId, deviceId = deviceId, request = sale) }.billId
            assertEquals(0, remainingOf(voucherId).compareTo(BigDecimal("40.00")), "round $round: the sale redeemed 10.00")

            val storno = suspend { bills.deleteBill(billerId, deviceId, billId.toString(), "BSR storno", restoreSession = restoreSession) }
            val (a, b) = race(storno, storno)

            val outcomes = listOf(a, b)
            assertEquals(1, outcomes.count { it.isSuccess }, "round $round: exactly one Storno; got ${outcomes.map { it.exceptionOrNull() }}")
            val refused = outcomes.mapNotNull { it.exceptionOrNull() }.single()
            if (refused !is PosException || refused.code != PosErrorCode.BILL_ALREADY_DELETED) {
                fail("round $round: the loser must be 409 BILL_ALREADY_DELETED, got $refused", refused)
            }
            assertEquals(HttpStatusCode.Conflict, refused.httpStatus, "round $round: the loser is a 409")
            val reverse = db.sql.longs("SELECT id FROM bill WHERE deleted_bill_id = ?", billId)
            assertEquals(1, reverse.size, "round $round: one reverse bill")
            val reverseId = reverse.single()
            val payments = db.sql.rows("SELECT id, payment_status, refunded_bill_id FROM payment WHERE bill_id = ? ORDER BY id", billId)
            assertEquals(2, payments.size, "round $round: the sale's two payments")
            payments.forEach { payment ->
                assertEquals(PaymentStatus.REFUNDED.name, payment["payment_status"], "round $round: payment ${payment["id"]} refunded")
                assertEquals(reverseId, payment.longOrNull("refunded_bill_id"), "round $round: refunded once, by the winner")
            }
            val handedBack = db.sql.long("SELECT count(*) FROM t_order_item WHERE duplicated_from_bill_id = ?", billId)
            assertEquals(if (restoreSession) 2L else 0L, handedBack, "round $round: the billed lines handed back once, or not at all")
            assertSessionState(round, sessionId, tws.tableId, reopened = restoreSession)
            assertEquals(0, remainingOf(voucherId).compareTo(VOUCHER_VALUE), "round $round: the voucher restored once: ${remainingOf(voucherId)}")
        }
    }

    /**
     * Session [sessionId] after a Storno: [reopened] — not completed, no end time, its table OCCUPIED with it as the
     * current session; otherwise still completed with its end time.
     */
    private fun assertSessionState(
        round: Int,
        sessionId: Long,
        tableId: Long,
        reopened: Boolean,
    ) {
        val session = db.sql.rows("SELECT completed, end_time FROM table_session WHERE table_session_id = ?", sessionId).single()
        assertEquals(!reopened, session.bool("completed"), "round $round: session completed = ${!reopened}")
        assertEquals(!reopened, session["end_time"] != null, "round $round: session end time set = ${!reopened}")
        if (!reopened) return
        val table = db.sql.rows("SELECT table_status, current_table_session_id FROM r_table WHERE table_id = ?", tableId).single()
        assertEquals(TableStatus.OCCUPIED.name, table["table_status"], "round $round: the table is OCCUPIED again")
        assertEquals(sessionId, table.longOrNull("current_table_session_id"), "round $round: the table points at the re-opened session")
    }

    /**
     * Two OPEN 10.00 lines ordered on session [sessionId] through the real order service; returns their ids. They
     * come from an order, so a re-opening Storno hands them back (an order-less line is a legacy quick sale it skips).
     */
    private fun orderedLines(
        sessionId: Long,
        tableId: Long,
    ): List<Long> {
        val line = OrderItemDto.CreateOrderItemRequestDto(productId = productId, unitPrice = "10.00")
        val order =
            runBlocking {
                orders.createOrder(
                    OrderDto.CreateOrderRequestDto(tableInfoId = sessionId, tableId = tableId, orderItems = listOf(line, line)),
                    billerId,
                    deviceId,
                    actorCapabilities = emptySet(),
                )
            }
        return db.sql.longs("SELECT id FROM t_order_item WHERE orders_id = ? ORDER BY id", order.orderId)
    }

    /** An INTERNAL voucher worth [VOUCHER_VALUE], sold on a PAID line of a session on table [soldAt]; returns its id. */
    private fun voucher(
        number: String,
        soldAt: String,
    ): Long {
        val soldOn = seed.tableWithSession(soldAt).sessionId
        val line = openLine(soldOn, ItemStatus.PAID)
        return seed.write { seed.repository<VoucherRepository>().create(NewVoucher(number, line, Decimal.parse(VOUCHER_VALUE.toPlainString()))).id }
    }

    private fun remainingOf(voucherId: Long): BigDecimal =
        db.sql
            .rows("SELECT remaining_value FROM voucher WHERE id = ?", voucherId)
            .single()
            .decimal("remaining_value")

    private companion object {
        val VOUCHER_VALUE = BigDecimal("50.00")

        const val ROUNDS = 20
        const val RACE_TIMEOUT_MS = 60_000L
    }
}
