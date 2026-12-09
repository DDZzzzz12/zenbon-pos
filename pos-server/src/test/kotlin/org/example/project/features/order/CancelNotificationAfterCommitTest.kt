package org.example.project.features.order

import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.runBlocking
import org.example.project.core.domain.dto.websocket.NotificationDto
import org.example.project.core.domain.enums.order.ItemStatus
import org.example.project.core.websocket.NotificationHub
import org.example.project.core.websocket.OutgoingFrame
import org.example.project.features.table.domain.repository.TableSessionRepository
import org.example.project.features.voucher.domain.models.VoucherRecord
import org.example.project.features.voucher.domain.repository.VoucherRedeemRepository
import org.example.project.features.voucher.domain.repository.VoucherRepository
import org.example.project.features.voucher.domain.service.VoucherLedger
import org.example.project.testutils.seed.TestDbScope
import org.example.project.testutils.seed.boolOrNull
import org.example.project.testutils.seed.long
import org.example.project.testutils.seed.testDbApp
import org.example.project.utils.formatter.currentTimeStamp
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import org.koin.core.context.GlobalContext
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * A cancel's table card goes out only once the cancellation committed. A cancel that fails after its writes (here
 * the voucher lookup of the cancelled `VOU` line, the last step before the card) rolls everything back and must
 * announce nothing: no table card, every line OPEN, no cancellation row. A cancel that succeeds sends exactly one
 * card, naming the session's owner rather than the canceller: OCCUPIED with the open rest when lines remain, the
 * table's status after the close when the cancel emptied the session.
 */
@Tag("testdb")
@DisplayName("cancelOrderItems sends its table card after commit")
class CancelNotificationAfterCommitTest {
    private val deviceId = "cancel-notification-device"

    @AfterEach
    fun tearDown() = NotificationHub.resetForTest()

    @Test
    fun `a cancel failing after its writes sends no table card and leaves nothing behind`() =
        testDbApp(
            setupData = { db ->
                val seed = CancelLineSeed.seed(db.seed, "CNF", deviceId, lines = 2, productNumber = "VOU")
                val real = GlobalContext.get().get<VoucherRepository>()
                val refusing =
                    object : VoucherRepository by real {
                        override fun byOrderItemIds(orderItemIds: Collection<Long>): Map<Long, VoucherRecord> =
                            throw IllegalStateException("voucher lookup refused")
                    }
                val service =
                    OrderItemServiceRig.orderItemService(
                        ledger = VoucherLedger(refusing, GlobalContext.get().get<VoucherRedeemRepository>(), ::currentTimeStamp),
                    )

                val out = runBlocking { observe() }
                val failure =
                    runBlocking {
                        runCatching { service.cancelOrderItems(seed.lineIds.take(1), seed.cancellerId, deviceId, "rollback test", seed.tableId) }
                            .exceptionOrNull()
                    }

                assertTrue(failure?.message?.contains("voucher lookup refused") == true, "the failure reaches the caller; got $failure")
                assertEquals(emptyList(), out.drainTableStatusUpdates(), "a rolled-back cancel announces nothing")
                assertEquals(0L, db.sql.long("SELECT count(*) FROM cancellation"), "no cancellation row survives the rollback")
                assertEquals(List(2) { ItemStatus.OPEN.name }, seed.lineIds.map { db.sql.string("SELECT item_status FROM t_order_item WHERE id = ?", it) })
            },
        ) { _, _ -> }

    /** The session's start time as the card carries it (`LocalDateTime.toString()` of the stored value). */
    private fun TestDbScope.sessionStartTime(sessionId: Long): String =
        seed
            .read { seed.repository<TableSessionRepository>().findById(sessionId) }!!
            .startTime
            .toString()

    @Test
    fun `a cancel leaving open lines sends one OCCUPIED card naming the session owner`() =
        testDbApp(
            setupData = { db ->
                val seed = CancelLineSeed.seed(db.seed, "CNO", deviceId, lines = 2)
                val service = OrderItemServiceRig.orderItemService()

                val out = runBlocking { observe() }
                runBlocking { service.cancelOrderItems(seed.lineIds.take(1), seed.cancellerId, deviceId, "partial", seed.tableId) }

                val card = out.drainTableStatusUpdates().single()
                val startTime = db.sessionStartTime(seed.sessionId)
                assertEquals(
                    NotificationDto.TableStatusUpdateDto(
                        timestamp = card.timestamp,
                        tableId = seed.tableId,
                        tableNumber = "CNO1",
                        status = "OCCUPIED",
                        sessionId = seed.sessionId,
                        sessionStartTime = startTime,
                        employeeId = card.employeeId,
                        employeeNumber = seed.ownerNumber,
                        isTraining = false,
                        openAmount = "4.00",
                    ),
                    card,
                )
            },
        ) { _, _ -> }

    @Test
    fun `a cancel emptying the session sends one card for the closed table naming the session owner`() =
        testDbApp(
            setupData = { db ->
                val seed = CancelLineSeed.seed(db.seed, "CNC", deviceId, lines = 2)
                val service = OrderItemServiceRig.orderItemService()

                val out = runBlocking { observe() }
                runBlocking { service.cancelOrderItems(seed.lineIds, seed.cancellerId, deviceId, "all", seed.tableId) }

                val card = out.drainTableStatusUpdates().single()
                val startTime = db.sessionStartTime(seed.sessionId)
                assertEquals(
                    NotificationDto.TableStatusUpdateDto(
                        timestamp = card.timestamp,
                        tableId = seed.tableId,
                        tableNumber = "CNC1",
                        status = "FREE",
                        sessionId = seed.sessionId,
                        sessionStartTime = startTime,
                        employeeId = card.employeeId,
                        employeeNumber = seed.ownerNumber,
                        isTraining = false,
                        openAmount = null,
                    ),
                    card,
                )
                assertEquals(
                    true,
                    db.sql
                        .rows("SELECT completed FROM table_session WHERE table_session_id = ?", seed.sessionId)
                        .single()
                        .boolOrNull("completed"),
                    "the cancel closed the session",
                )
            },
        ) { _, _ -> }

    private fun Channel<OutgoingFrame>.drainTableStatusUpdates(): List<NotificationDto.TableStatusUpdateDto> {
        val updates = mutableListOf<NotificationDto.TableStatusUpdateDto>()
        while (true) {
            val frame = tryReceive().getOrNull() ?: break
            val msg = (frame as? OutgoingFrame.Event)?.event?.message
            if (msg is NotificationDto.TableStatusUpdateDto) updates += msg
        }
        return updates
    }

    private suspend fun observe(): Channel<OutgoingFrame> {
        val out = Channel<OutgoingFrame>(Channel.UNLIMITED)
        NotificationHub.addSseConnection(connectionId = "obs", employeeId = "obs", outgoing = out)
        return out
    }
}
