package org.example.project.features.payment

import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.runBlocking
import org.example.project.core.domain.dto.payment.PaymentTypeDto
import org.example.project.core.domain.dto.websocket.NotificationDto
import org.example.project.core.domain.enums.websocket.ChangeEntityType
import org.example.project.core.domain.enums.websocket.DataChangeOperation
import org.example.project.core.websocket.NotificationHub
import org.example.project.core.websocket.OutgoingFrame
import org.example.project.db.Transactor
import org.example.project.features.payment.data.service.PaymentTypeServiceImpl
import org.example.project.features.payment.domain.models.PaymentTypeRecord
import org.example.project.features.payment.domain.repository.PaymentTypeRepository
import org.example.project.features.payment.domain.service.PaymentTypeService
import org.example.project.infrastructure.errors.PosException
import org.example.project.testutils.seed.testDbApp
import org.example.project.utils.errorHandling.OperationAuditor
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Tag
import org.koin.core.context.GlobalContext
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

/**
 * Review Focus 1: the data-change hint leaves only after the write has committed. A hint sent from
 * inside the transaction reaches clients that then read the row before the commit (or a row that the
 * rollback removes).
 *
 * Each test registers an observer SSE connection on [NotificationHub] and drains the queued frames; the
 * emit is enqueued synchronously, so by the time the suspend service call returns the frame is queued.
 */
@Tag("testdb")
class PaymentTypeNotificationAfterCommitTest {
    @AfterEach
    fun tearDown() = NotificationHub.resetForTest()

    private suspend fun observe(): Channel<OutgoingFrame> {
        val out = Channel<OutgoingFrame>(Channel.UNLIMITED)
        NotificationHub.addSseConnection(connectionId = "obs", employeeId = "obs", outgoing = out)
        return out
    }

    private fun Channel<OutgoingFrame>.drainDataChanges(): List<NotificationDto.DataChangeNotificationDto> {
        val changes = mutableListOf<NotificationDto.DataChangeNotificationDto>()
        while (true) {
            val frame = tryReceive().getOrNull() ?: break
            val msg = (frame as? OutgoingFrame.Event)?.event?.message
            if (msg is NotificationDto.DataChangeNotificationDto && msg.entityType == ChangeEntityType.PAYMENT_TYPE) changes += msg
        }
        return changes
    }

    private fun <T> inKoin(block: suspend (employeeId: String) -> T) =
        testDbApp(
            setupData = { db ->
                val manager = db.seed.manager(employeeNumber = "PT_MGR", username = "pt_mgr")
                runBlocking { block(manager.id.toString()) }
            },
        ) { _, db -> }

    private inline fun <reified T : Any> get(): T = GlobalContext.get().get<T>()

    private fun create(name: String) = PaymentTypeDto.CreatePaymentTypeRequestDto(name = name)

    @Test
    fun `create sends exactly one CREATED hint for the new id`() =
        inKoin { employeeId ->
            val service = get<PaymentTypeService>()
            val out = observe()
            val created = service.createPaymentType(employeeId, create("NOTIFY_CREATE"))
            val changes = out.drainDataChanges()
            assertEquals(1, changes.size)
            assertEquals(DataChangeOperation.CREATED, changes.single().operation)
            assertEquals(created.id.toString(), changes.single().entityId)
        }

    @Test
    fun `update sends exactly one UPDATED hint`() =
        inKoin { employeeId ->
            val service = get<PaymentTypeService>()
            val created = service.createPaymentType(employeeId, create("NOTIFY_UPDATE"))
            val out = observe()
            service.updatePaymentType(employeeId, created.id, PaymentTypeDto.UpdatePaymentTypeRequestDto(isActive = false))
            val changes = out.drainDataChanges()
            assertEquals(1, changes.size)
            assertEquals(DataChangeOperation.UPDATED, changes.single().operation)
            assertEquals(created.id.toString(), changes.single().entityId)
        }

    @Test
    fun `delete sends exactly one DELETED hint`() =
        inKoin { employeeId ->
            val service = get<PaymentTypeService>()
            val created = service.createPaymentType(employeeId, create("NOTIFY_DELETE"))
            val out = observe()
            service.deletePaymentType(employeeId, created.id)
            val changes = out.drainDataChanges()
            assertEquals(1, changes.size)
            assertEquals(DataChangeOperation.DELETED, changes.single().operation)
            assertEquals(created.id.toString(), changes.single().entityId)
        }

    @Test
    fun `a duplicate name sends no hint`() =
        inKoin { employeeId ->
            val service = get<PaymentTypeService>()
            service.createPaymentType(employeeId, create("NOTIFY_DUPLICATE"))
            val out = observe()
            assertFailsWith<PosException> { service.createPaymentType(employeeId, create("NOTIFY_DUPLICATE")) }
            assertEquals(emptyList(), out.drainDataChanges())
        }

    @Test
    fun `a write that fails after the repository created the row sends no hint and leaves no row`() =
        inKoin { employeeId ->
            val real = get<PaymentTypeRepository>()
            val tx = get<Transactor>()
            val failing =
                object : PaymentTypeRepository by real {
                    override fun createPaymentType(
                        name: String,
                        en: String?,
                        ch: String?,
                        isCash: Boolean,
                        isActive: Boolean,
                        createsReceivable: Boolean,
                        isVoucher: Boolean,
                    ): PaymentTypeRecord {
                        real.createPaymentType(name, en, ch, isCash, isActive, createsReceivable, isVoucher)
                        error("fails after the insert")
                    }
                }
            val service = PaymentTypeServiceImpl(failing, tx, get<OperationAuditor>())
            val before = tx.run { real.countPaymentTypes() }
            val out = observe()

            assertFailsWith<IllegalStateException> { service.createPaymentType(employeeId, create("NOTIFY_ROLLBACK")) }

            assertEquals(before, tx.run { real.countPaymentTypes() })
            assertEquals(emptyList(), out.drainDataChanges())
        }
}
