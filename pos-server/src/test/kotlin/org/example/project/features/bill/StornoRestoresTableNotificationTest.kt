package org.example.project.features.bill

import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.runBlocking
import org.example.project.core.domain.dto.bill.BillDto
import org.example.project.core.domain.dto.payment.PaymentDto
import org.example.project.core.domain.dto.websocket.NotificationDto
import org.example.project.core.domain.enums.order.ItemStatus
import org.example.project.core.domain.enums.rTable.TableStatus
import org.example.project.core.websocket.NotificationHub
import org.example.project.core.websocket.OutgoingFrame
import org.example.project.features.bill.data.service.BillNumberTracker
import org.example.project.features.bill.domain.service.BillService
import org.example.project.testutils.seed.TestDbScope
import org.example.project.testutils.seed.bool
import org.example.project.testutils.seed.sales.historicOrder
import org.example.project.testutils.seed.sales.orderLine
import org.example.project.testutils.seed.terminal
import org.example.project.testutils.seed.testDbApp
import org.example.project.utils.formatter.currentTimeStamp
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import org.koin.core.context.GlobalContext
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * E2E-2026-09-18 #11: a storno re-opens the table's session (OCCUPIED, the items back on it), but
 * sent no table-status update — every floor plan kept showing the table "Frei" until a restart,
 * and the forgotten open session then blocked the Z-Bon.
 *
 * On TestDb (step 5 S4e): seeded through the repositories (the order parent with the row builder), read with SQL.
 */
@Tag("testdb")
class StornoRestoresTableNotificationTest {
    private val deviceId = "storno-restore-device"

    @AfterEach
    fun tearDown() {
        NotificationHub.resetForTest()
        BillNumberTracker.clearAll()
    }

    private fun Channel<OutgoingFrame>.drainTableStatusUpdates(): List<NotificationDto.TableStatusUpdateDto> {
        val updates = mutableListOf<NotificationDto.TableStatusUpdateDto>()
        while (true) {
            val frame = tryReceive().getOrNull() ?: break
            val msg = (frame as? OutgoingFrame.Event)?.event?.message
            if (msg is NotificationDto.TableStatusUpdateDto) updates += msg
        }
        return updates
    }

    private fun TestDbScope.sessionCompleted(sessionId: Long): Boolean =
        sql.rows("SELECT completed FROM table_session WHERE table_session_id = ?", sessionId).single().bool("completed")

    @Test
    fun `a storno that re-opens the session tells the floor plans the table is occupied`() =
        testDbApp(
            setupData = { db ->
                val seed = db.seed
                val manager = seed.manager(employeeNumber = "SR_MGR", username = "sr_mgr")
                val category = seed.category("SR_Cat")
                val product = seed.product(category.id, "SR_Prod", "SR_P")
                val vat = seed.defaultVatRates().first()
                val cash = seed.paymentType("SR_Cash")
                val tws = seed.tableWithSession("SR_T")
                seed.terminal(deviceId, "SR-CLIENT")
                val itemId = seed.orderLine(tws.sessionId, product.id, vat, "10.00")
                val service = GlobalContext.get().get<BillService>()
                // Paying the only item completes the session and frees the table.
                val bill =
                    runBlocking {
                        service.createBill(
                            employeeId = manager.id.toString(),
                            deviceId = deviceId,
                            request =
                                BillDto.CreateBillRequestDto(
                                    tableSessionId = tws.sessionId,
                                    orderItems = listOf(itemId),
                                    billAmount = "10.00",
                                    payments = listOf(PaymentDto.PaymentRequest(amount = "10.00", paymentTypeId = cash.id)),
                                ),
                        )
                    }
                assertTrue(db.sessionCompleted(tws.sessionId), "precondition: the bill closed the session")

                val updates =
                    runBlocking {
                        val out = Channel<OutgoingFrame>(Channel.UNLIMITED)
                        NotificationHub.addSseConnection(connectionId = "obs", employeeId = "obs", outgoing = out)
                        service.deleteBill(
                            employeeId = manager.id.toString(),
                            deviceId = deviceId,
                            billId = bill.billId.toString(),
                            deletingReason = "Falsch gebucht",
                        )
                        out.drainTableStatusUpdates()
                    }

                val update = updates.single { it.tableId == tws.tableId }
                assertEquals(TableStatus.OCCUPIED.name, update.status.toString())
                assertEquals(tws.sessionId, update.sessionId)
            },
        ) { _, _ -> }

    /**
     * emu18 NOTE-g: a partial bill leaves the session open; its Storno with the reopen switch on
     * hands the paid items back to that still-live session. The open amount grew, but only a
     * re-opened *completed* session was announced, so every card kept the old amount.
     */
    @Test
    fun `a storno that hands items back to a still-open session announces the new open amount`() =
        testDbApp(
            setupData = { db ->
                val seed = db.seed
                val manager = seed.manager(employeeNumber = "SR_MGR2", username = "sr_mgr2")
                val category = seed.category("SR_Cat2")
                val product = seed.product(category.id, "SR_Prod2", "SR_P2")
                val vat = seed.defaultVatRates().first()
                val cash = seed.paymentType("SR_Cash2")
                val tws = seed.tableWithSession("SR_T2")
                seed.terminal(deviceId, "SR-CLIENT")
                // Only items with a parent order are handed back for re-billing.
                val order = seed.historicOrder(tws.sessionId, manager.id, "ORD-SR2-1", currentTimeStamp(), "8.9000")
                val paidItemId = seed.orderLine(tws.sessionId, product.id, vat, "6.00", orderId = order)
                val openItemId = seed.orderLine(tws.sessionId, product.id, vat, "2.90", orderId = order)
                val service = GlobalContext.get().get<BillService>()
                // Paying one of two items leaves the session open (the partial bill RE-19 in emu18).
                val bill =
                    runBlocking {
                        service.createBill(
                            employeeId = manager.id.toString(),
                            deviceId = deviceId,
                            request =
                                BillDto.CreateBillRequestDto(
                                    tableSessionId = tws.sessionId,
                                    orderItems = listOf(paidItemId),
                                    billAmount = "6.00",
                                    payments = listOf(PaymentDto.PaymentRequest(amount = "6.00", paymentTypeId = cash.id)),
                                ),
                        )
                    }
                assertTrue(!db.sessionCompleted(tws.sessionId), "precondition: the partial bill left the session open")
                assertEquals(ItemStatus.OPEN.name, db.sql.string("SELECT item_status FROM t_order_item WHERE id = ?", openItemId))

                val updates =
                    runBlocking {
                        val out = Channel<OutgoingFrame>(Channel.UNLIMITED)
                        NotificationHub.addSseConnection(connectionId = "obs", employeeId = "obs", outgoing = out)
                        service.deleteBill(
                            employeeId = manager.id.toString(),
                            deviceId = deviceId,
                            billId = bill.billId.toString(),
                            deletingReason = "Falsch gebucht",
                            restoreSession = true,
                        )
                        out.drainTableStatusUpdates()
                    }

                val update = updates.single { it.tableId == tws.tableId }
                assertEquals(TableStatus.OCCUPIED.name, update.status.toString())
                assertEquals(tws.sessionId, update.sessionId)
                assertEquals("8.90", update.openAmount)
            },
        ) { _, _ -> }
}
