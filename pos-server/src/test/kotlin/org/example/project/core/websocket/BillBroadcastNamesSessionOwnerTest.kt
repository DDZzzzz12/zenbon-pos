package org.example.project.core.websocket

import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.runBlocking
import org.example.project.core.domain.dto.bill.BillDto
import org.example.project.core.domain.dto.payment.PaymentDto
import org.example.project.core.domain.dto.websocket.NotificationDto
import org.example.project.features.bill.domain.service.BillService
import org.example.project.testutils.seed.invoicing.deviceTerminal
import org.example.project.testutils.seed.testDbApp
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import org.koin.core.context.GlobalContext
import kotlin.test.assertEquals

/**
 * A table card names the employee who owns the session, not whoever billed part of it.
 *
 * The partial-payment branch of the bill create (then `BillServiceImpl.createBillInternal`) passed `employee = employee` —
 * the biller — to `createTableStatusUpdateDto`. With round-robin owners and a third employee (or a
 * manager) billing one table, every device relabelled the card with the biller until the next
 * authoritative fetch; the database owner never changed (QA observation 2026-10-31). The cancel
 * branch had the same defect and was fixed in `CancelBroadcastNamesSessionOwnerTest`.
 */
@Tag("testdb")
@DisplayName("Partial-bill broadcast — the table card names the session owner")
class BillBroadcastNamesSessionOwnerTest {
    private val deviceId = "bill-owner-test-device"

    @AfterEach
    fun tearDown() = NotificationHub.resetForTest()

    @Test
    fun `a partial bill by someone else keeps the session owner on the card`() =
        testDbApp(
            setupData = { db ->
                val seed = db.seed
                val owner = seed.cashier(employeeNumber = "BO_OWNER", username = "bo_owner")
                val biller = seed.manager(employeeNumber = "BO_ACTOR", username = "bo_actor")
                val category = seed.category(name = "BO_Cat")
                val product = seed.product(categoryId = category.id, name = "BO_Prod", productNumber = "BO_P")
                val vat = seed.defaultVatRates().first()
                val cash = seed.paymentType(name = "BO_Cash")
                val tws = seed.tableWithSession(tableNumber = "BO_TBL", owner = owner.id)
                seed.deviceTerminal(deviceId, "BO-CLIENT")

                // Two OPEN items, one billed: the session survives, which is the branch that broadcasts.
                val ids = (1..2).map { seed.orderItem(tws.sessionId, product.id, "10.00", vat) }

                val updates =
                    runBlocking {
                        val out = Channel<OutgoingFrame>(Channel.UNLIMITED)
                        NotificationHub.addSseConnection(connectionId = "obs", employeeId = "obs", outgoing = out)
                        GlobalContext.get().get<BillService>().createBill(
                            employeeId = biller.id.toString(),
                            deviceId = deviceId,
                            request =
                                BillDto.CreateBillRequestDto(
                                    tableSessionId = tws.sessionId,
                                    orderItems = listOf(ids.first()),
                                    billAmount = "10.00",
                                    payments = listOf(PaymentDto.PaymentRequest(amount = "10.00", paymentTypeId = cash.id)),
                                ),
                        )
                        buildList {
                            while (true) {
                                val frame = out.tryReceive().getOrNull() ?: break
                                val msg = (frame as? OutgoingFrame.Event)?.event?.message
                                if (msg is NotificationDto.TableStatusUpdateDto) add(msg)
                            }
                        }
                    }

                assertEquals(
                    "BO_OWNER",
                    updates.single().employeeNumber,
                    "the card must keep naming the session's waiter, not the employee who billed",
                )
            },
        ) { _, _ -> }
}
