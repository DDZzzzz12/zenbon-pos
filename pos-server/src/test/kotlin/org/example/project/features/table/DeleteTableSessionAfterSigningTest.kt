package org.example.project.features.table

import io.ktor.http.HttpStatusCode
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.example.project.core.domain.dto.order.OrderItemDto
import org.example.project.core.domain.dto.websocket.NotificationDto
import org.example.project.core.domain.enums.order.ItemStatus
import org.example.project.core.domain.enums.rTable.TableStatus
import org.example.project.core.domain.enums.setup.TseMode
import org.example.project.core.error.PosErrorCode
import org.example.project.core.websocket.PendingBillingRequestStore
import org.example.project.features.employee.domain.models.EmployeeRecord
import org.example.project.features.order.domain.repository.OrderItemRepository
import org.example.project.features.order.domain.service.OrderItemService
import org.example.project.features.table.data.service.RTableServiceImpl
import org.example.project.features.table.domain.service.RTableService
import org.example.project.infrastructure.errors.PosException
import org.example.project.testutils.seed.SeededSession
import org.example.project.testutils.seed.TestDbScope
import org.example.project.testutils.seed.bool
import org.example.project.testutils.seed.fiscalTerminal
import org.example.project.testutils.seed.long
import org.example.project.testutils.seed.longOrNull
import org.example.project.testutils.seed.orderItemInSession
import org.example.project.testutils.seed.setTseMode
import org.example.project.testutils.seed.testDbApp
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import org.koin.core.context.GlobalContext
import java.util.concurrent.atomic.AtomicReference
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * `deleteTableSession` after `cancelOrderItems` returned: the cancellations are signed on the TSE by then, so the
 * close that follows runs under `NonCancellable`. The real [OrderItemService] does the cancelling (TSE in
 * simulation); a decorator around it stages what happens right after the cancel. On TestDb.
 */
@Tag("testdb")
class DeleteTableSessionAfterSigningTest {
    private val deviceId = "delete-session-after-signing-device"

    private fun TestDbScope.setup() {
        seed.admin()
        seed.setTseMode(TseMode.SIMULATION)
        seed.fiscalTerminal(deviceId = deviceId, clientId = "TER-DSAS")
    }

    private fun TestDbScope.admin(): EmployeeRecord = seed.employeeByUsername("admin")

    /** The real service wiring, with [orderItems] in place of the bound item service. */
    private fun serviceWith(orderItems: OrderItemService): RTableServiceImpl {
        val koin = GlobalContext.get()
        return RTableServiceImpl(
            lifecycle = koin.get(),
            configManager = koin.get(),
            tableRepository = koin.get(),
            sessions = koin.get(),
            sessionResponses = koin.get(),
            transferRepository = koin.get(),
            orderItems = koin.get(),
            orderItemService = orderItems,
            combinableTablesRepository = koin.get(),
            ownerPolicy = koin.get(),
            employees = koin.get(),
            tx = koin.get(),
            locationTypes = koin.get(),
            auditor = koin.get(),
        )
    }

    /**
     * Delegates every call to the real item service. Around `cancelOrderItems` it runs [beforeCancel], hands the
     * delegate only the ids [cancelOnly] keeps, and then runs [afterCancel] with the ids it was asked to cancel.
     */
    private fun decorated(
        beforeCancel: suspend () -> Unit = {},
        cancelOnly: (List<Long>) -> List<Long> = { it },
        afterCancel: suspend (List<Long>) -> Unit = {},
    ): OrderItemService {
        val delegate = GlobalContext.get().get<OrderItemService>()
        return object : OrderItemService by delegate {
            override suspend fun cancelOrderItems(
                item: List<Long>,
                employeeId: String,
                deviceId: String,
                reason: String?,
                sourceTableId: Long,
            ): OrderItemDto.OrderItemOperationResultDto {
                beforeCancel()
                val result = delegate.cancelOrderItems(cancelOnly(item), employeeId, deviceId, reason, sourceTableId)
                afterCancel(item)
                return result
            }
        }
    }

    /**
     * What the delete call itself did, seen from inside its coroutine: whether it returned normally, and what it
     * threw. A cancelled job looks cancelled from outside whatever the call did, so only this view can tell a
     * rethrown cancellation from a swallowed one.
     */
    private data class CallOutcome(
        val returned: Boolean,
        val thrown: Throwable?,
    )

    private fun deleteSession(
        service: RTableServiceImpl,
        tws: SeededSession,
        employee: EmployeeRecord,
    ): CallOutcome =
        runBlocking {
            val outcome = AtomicReference<CallOutcome>()
            // A detached job, so the call's own failure or cancellation does not cancel this scope. Recorded from
            // inside the coroutine: a cancelled job's result never reaches an `await`.
            CoroutineScope(Dispatchers.IO)
                .launch {
                    try {
                        service.deleteTableSession(tws.tableId, employee.id.toString(), deviceId, "Falscher Tisch")
                        outcome.set(CallOutcome(returned = true, thrown = null))
                    } catch (e: CancellationException) {
                        outcome.set(CallOutcome(returned = false, thrown = e))
                        throw e
                    } catch (e: Exception) {
                        outcome.set(CallOutcome(returned = false, thrown = e))
                    }
                }.join()
            checkNotNull(outcome.get()) { "the call recorded no outcome" }
        }

    private fun assertCancellationReachedTheCaller(outcome: CallOutcome) {
        assertFalse(outcome.returned, "the call must not return normally to a cancelled caller")
        assertIs<CancellationException>(outcome.thrown, "the cancellation must reach the caller")
    }

    /** One DELETE_TABLE_SESSION audit row, the success row. */
    private fun TestDbScope.assertOneSuccessRow() {
        val reasons = sql.strings("SELECT reason FROM transaction_audit_log WHERE operation = 'DELETE_TABLE_SESSION' ORDER BY id")
        assertEquals(1, reasons.size, "exactly one DELETE_TABLE_SESSION audit row: $reasons")
        assertEquals("Success", reasons.single(), "the delete committed, so its row is the success row")
    }

    private fun TestDbScope.completed(sessionId: Long): Boolean =
        sql.rows("SELECT completed FROM table_session WHERE table_session_id = ?", sessionId).single().bool("completed")

    /** The table's status and current session. */
    private fun TestDbScope.tableState(tableId: Long): Pair<String, Long?> =
        sql.rows("SELECT table_status, current_table_session_id FROM r_table WHERE table_id = ?", tableId).single().let {
            it["table_status"] as String to it.longOrNull("current_table_session_id")
        }

    private fun parkBillingRequest(
        tws: SeededSession,
        employee: EmployeeRecord,
    ) = PendingBillingRequestStore.add(
        employee.id.toString(),
        NotificationDto.BillingRequestNotificationDto(
            timestamp = "2026-11-08T12:00:00",
            tableId = tws.tableId,
            tableNumber = "DSAS",
            requestingEmployeeNumber = "ADM001",
        ),
    )

    @Test
    fun `the session closes although the caller is cancelled after the items were cancelled`() =
        testDbApp(setupData = { it.setup() }) { _, db ->
            val admin = db.admin()
            val tws = db.seed.tableWithSession("DSAS1")
            db.seed.orderItemInSession(tws.sessionId, ItemStatus.OPEN)
            parkBillingRequest(tws, admin)
            val service = serviceWith(decorated(afterCancel = { currentCoroutineContext().job.cancel() }))

            val outcome = deleteSession(service, tws, admin)

            assertCancellationReachedTheCaller(outcome)
            assertTrue(db.completed(tws.sessionId), "the session must be completed")
            val (status, current) = db.tableState(tws.tableId)
            assertEquals(TableStatus.FREE.name, status)
            assertNull(current, "the table must point at no session")
            db.assertOneSuccessRow()
            assertTrue(
                PendingBillingRequestStore.getForEmployee(admin.id.toString()).none { it.tableId == tws.tableId },
                "the ended session's pending billing request must be cleared",
            )
        }

    /**
     * Another till adds an item between the delete's item read and its close. The item is added before the
     * delegate runs: `cancelOrderItems` closes the session itself when it cancels the last OPEN item, so an item
     * added after it returned would land on an already completed session.
     */
    @Test
    fun `items added between cancel and close still answer 409`() =
        testDbApp(setupData = { it.setup() }) { _, db ->
            val admin = db.admin()
            val tws = db.seed.tableWithSession("DSAS2")
            db.seed.orderItemInSession(tws.sessionId, ItemStatus.OPEN)
            val service = serviceWith(decorated(beforeCancel = { db.seed.orderItemInSession(tws.sessionId, ItemStatus.OPEN) }))

            val outcome = deleteSession(service, tws, admin)

            val thrown = outcome.thrown
            assertIs<PosException>(thrown, "expected a refusal, got $thrown")
            assertEquals(PosErrorCode.TABLE_HAS_ACTIVE_SESSION, thrown.code)
            assertEquals(HttpStatusCode.Conflict, thrown.httpStatus)
            assertFalse(db.completed(tws.sessionId), "the session must stay open")
            assertEquals(tws.sessionId, db.tableState(tws.tableId).second)
        }

    /**
     * The close itself ends the session while the caller is cancelled. The delegate cancels only the first of two
     * OPEN items, so `cancelOrderItems` leaves the session open; the second is then settled elsewhere (PAID), and
     * the caller is cancelled before the close runs. The close must still complete the session and free the table.
     */
    @Test
    fun `the close itself completes the session while the caller is cancelled`() =
        testDbApp(setupData = { it.setup() }) { _, db ->
            val admin = db.admin()
            val tws = db.seed.tableWithSession("DSAS3")
            db.seed.orderItemInSession(tws.sessionId, ItemStatus.OPEN)
            db.seed.orderItemInSession(tws.sessionId, ItemStatus.OPEN)
            val service =
                serviceWith(
                    decorated(
                        cancelOnly = { it.take(1) },
                        afterCancel = { asked ->
                            db.seed.write { db.seed.repository<OrderItemRepository>().setStatus(listOf(asked.last()), ItemStatus.PAID) }
                            currentCoroutineContext().job.cancel()
                        },
                    ),
                )

            val outcome = deleteSession(service, tws, admin)

            assertCancellationReachedTheCaller(outcome)
            assertTrue(db.completed(tws.sessionId), "the close must complete the session")
            val (status, current) = db.tableState(tws.tableId)
            assertEquals(TableStatus.FREE.name, status)
            assertNull(current, "the table must point at no session")
            db.assertOneSuccessRow()
        }

    /**
     * `cancelOrderItems` ends the session and frees the table; another till opens the table again before the close
     * takes the lock. The close must leave that new session alone and still report the delete as done.
     */
    @Test
    fun `a table reopened between cancel and close keeps its new session`() =
        testDbApp(setupData = { it.setup() }) { _, db ->
            val admin = db.admin()
            val tws = db.seed.tableWithSession("DSAS4")
            db.seed.orderItemInSession(tws.sessionId, ItemStatus.OPEN)
            val opener = GlobalContext.get().get<RTableService>()
            var reopened = 0L
            val service =
                serviceWith(
                    decorated(
                        afterCancel = {
                            reopened = opener.getOrCreateSessionByTableId(tws.tableId, admin.id.toString()).id
                        },
                    ),
                )

            val outcome = deleteSession(service, tws, admin)

            assertTrue(outcome.returned, "the delete must succeed, got ${outcome.thrown}")
            assertTrue(db.completed(tws.sessionId), "the deleted session must be completed")
            assertFalse(db.completed(reopened), "the reopened session must stay open")
            assertEquals(0L, db.sql.long("SELECT count(*) FROM t_order_item WHERE table_session_id = ?", reopened), "the reopened session must be untouched")
            val (status, current) = db.tableState(tws.tableId)
            assertEquals(TableStatus.OCCUPIED.name, status)
            assertEquals(reopened, current, "the table must still point at the new session")
            db.assertOneSuccessRow()
        }
}
