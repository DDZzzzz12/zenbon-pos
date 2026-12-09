package org.example.project.features.order

import kotlinx.coroutines.runBlocking
import org.example.project.core.auth.PriceAuthority
import org.example.project.core.domain.dto.order.OrderDto
import org.example.project.core.domain.dto.order.OrderItemDto
import org.example.project.core.domain.enums.tse.TseEntityType
import org.example.project.features.bill.domain.service.SaleSigningKind
import org.example.project.testutils.seed.fiscalTerminal
import org.example.project.testutils.seed.sales.markDeposit
import org.example.project.testutils.seed.sales.singleOptionGroup
import org.example.project.testutils.seed.testDbApp
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import org.koin.core.context.GlobalContext
import kotlin.test.assertEquals

/**
 * What `OrderItemService.cancelOrderItems` hands the TSE for a cancel of three lines: ONE Bestellung-V1 payload over
 * the cancelled lines with their quantities negated (the reversal sign lives in MENGE, the price stays the gross
 * unit price), signed once for the whole batch. The lines come from a real `createOrder`: two custom prices `16.9`
 * and `16.90` (one stored value, so one Bestellzeile), a burger with an option, then a discounted pair and a
 * deposit line. [FIRST_PROCESS_DATA] and [SECOND_PROCESS_DATA] are byte-identical to what the entity-based cancel
 * signed; they must never change.
 *
 * The real services run on TestDb (step 5 S4e); only the sale signing (a recorder) is replaced.
 */
@Tag("testdb")
@DisplayName("cancelOrderItems signs today's Bestellung-V1 payload over the cancelled lines (characterisation)")
class CancelSigningPayloadCharacterisationTest {
    private val deviceId = "cancel-payload-device"

    @Test
    fun `a three-line cancel signs today's negated payload once, under the batch id`() =
        testDbApp(
            setupData = { db ->
                val seed = db.seed
                val manager = seed.manager(employeeNumber = "CC_MGR", username = "cc_mgr")
                seed.defaultVatRates()
                seed.fiscalTerminal(deviceId, "TERM-CC")
                val tws = seed.tableWithSession("CC1")
                val food = seed.category("CC_Food")
                val schnitzel = seed.product(food.id, "Schnitzel", "CC_S", "16.9000")
                val pils = seed.product(food.id, "Pils \"hell\"", "CC_P", "10.0000")
                val burger = seed.product(food.id, "Burger", "CC_B", "12.0000")
                val pfand = seed.product(food.id, "Pfand 0,25", "CC_D", "0.2500")
                seed.markDeposit(pfand.id)
                val (optionId, groupId) = seed.singleOptionGroup(burger.id, "Cheese", "Toppings", delta = "1.5000")
                val employeeId = manager.id.toString()
                runBlocking {
                    OrderServiceRig.orderService().createOrder(
                        request =
                            OrderDto.CreateOrderRequestDto(
                                tableInfoId = tws.sessionId,
                                tableId = tws.tableId,
                                orderItems =
                                    listOf(
                                        OrderItemDto.CreateOrderItemRequestDto(productId = schnitzel.id, unitPrice = "16.9", customPrice = true),
                                        OrderItemDto.CreateOrderItemRequestDto(productId = schnitzel.id, unitPrice = "16.90", customPrice = true),
                                        OrderItemDto.CreateOrderItemRequestDto(
                                            productId = burger.id,
                                            unitPrice = "12.00",
                                            selections = listOf(OrderItemDto.SelectedOptionRequestDto(optionId = optionId, groupId = groupId, quantity = 1)),
                                        ),
                                        OrderItemDto.CreateOrderItemRequestDto(productId = pils.id, unitPrice = "10.00", quantity = 2, discount = 0.85),
                                        OrderItemDto.CreateOrderItemRequestDto(productId = pfand.id, unitPrice = "0.25"),
                                    ),
                            ),
                        employeeId = employeeId,
                        deviceId = deviceId,
                        actorCapabilities = setOf(PriceAuthority.CUSTOM_PRICE_AUTHORITY),
                    )
                }
                // By id: schnitzel 16.9, schnitzel 16.90, burger with cheese, pils, pils, pfand.
                val lines = db.sql.longs("SELECT id FROM t_order_item ORDER BY id")
                assertEquals(6, lines.size, "fixture sanity: six lines were ordered")

                val signing = RecordingSaleSigning(GlobalContext.get().get())
                val service = OrderItemServiceRig.orderItemService(signing = signing)

                fun cancel(ids: List<Long>) =
                    runBlocking {
                        service.cancelOrderItems(
                            item = ids,
                            employeeId = employeeId,
                            deviceId = deviceId,
                            reason = "characterisation",
                            sourceTableId = tws.tableId,
                        )
                    }

                val first = cancel(listOf(lines[2], lines[0], lines[1]))
                val second = cancel(listOf(lines[3], lines[4], lines[5]))

                assertEquals(2, signing.requests.size, "each cancel signs once")
                val (firstSigned, secondSigned) = signing.requests
                assertEquals(FIRST_PROCESS_DATA, firstSigned.processData, "the cancellation payload must stay byte-identical")
                assertEquals(SECOND_PROCESS_DATA, secondSigned.processData, "the cancellation payload must stay byte-identical")
                signing.requests.forEach { signed ->
                    assertEquals(SaleSigningKind.ORDER, signed.kind)
                    assertEquals(TseEntityType.CANCELLATION, signed.entityType)
                    assertEquals("TERM-CC", signed.clientId)
                }
                assertEquals(listOf(lines[0], lines[1], lines[2]), first.processedItemIds)
                assertEquals("47.30", first.totalAmount)
                assertEquals(listOf(lines[3], lines[4], lines[5]), second.processedItemIds)
                assertEquals("17.25", second.totalAmount)

                val batchOf = { ids: List<Long> ->
                    ids.flatMap { db.sql.strings("SELECT batch_id FROM cancellation WHERE order_item_id = ?", it) }.toSet()
                }
                assertEquals(setOf(firstSigned.referenceId), batchOf(lines.subList(0, 3)), "the first batch is signed under its batch id")
                assertEquals(setOf(secondSigned.referenceId), batchOf(lines.subList(3, 6)), "the second batch is signed under its batch id")
            },
        ) { _, _ -> }

    private companion object {
        const val FIRST_PROCESS_DATA = "-2;\"Schnitzel\";16.90\r-1;\"Burger\";13.50"
        const val SECOND_PROCESS_DATA = "-2;\"Pils \"\"hell\"\"\";8.50\r-1;\"Pfand 0,25\";0.25"
    }
}
