package org.example.project.service

import kotlinx.coroutines.runBlocking
import org.example.project.core.domain.dto.order.OrderDto
import org.example.project.core.domain.dto.order.OrderItemDto
import org.example.project.features.order.domain.service.OrderService
import org.example.project.testutils.seed.services.orderTerminalClientId
import org.example.project.testutils.seed.terminal
import org.example.project.testutils.seed.testDbApp
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import org.koin.core.context.GlobalContext
import kotlin.test.assertEquals

/**
 * A3 Task 2: `order.terminal` must be persisted at creation so DSFinV-K `posTerminalId` (and the
 * TSE pending-bill sweeper) can recover order origin. Before this fix the FK was resolved
 * (to derive the TSE `clientId`) but never written back onto `createdOrder`, so it stayed NULL
 * for every order ever created. On TestDb.
 */
@Tag("testdb")
@DisplayName("Order.terminal is persisted on creation (DSFinV-K origin)")
class OrderTerminalLinkTest {
    @Test
    fun `createOrder links the resolved terminal onto the order`() =
        testDbApp(
            setupData = { db ->
                val manager = db.seed.manager(employeeNumber = "OTL_MGR", username = "otl_mgr")
                val category = db.seed.category(name = "OTL_Cat")
                val product = db.seed.product(category.id, name = "OTL_Prod", productNumber = "OTL_P", price = "5.0000")
                db.seed.defaultVatRates()
                val tws = db.seed.tableWithSession(tableNumber = "OTL_TBL")
                val deviceId = "otl-device"
                val terminalClientId = "OTL-CLIENT"
                db.seed.terminal(deviceId = deviceId, clientId = terminalClientId)

                val service = GlobalContext.get().get<OrderService>()
                val response =
                    runBlocking {
                        service.createOrder(
                            request =
                                OrderDto.CreateOrderRequestDto(
                                    tableInfoId = tws.sessionId,
                                    tableId = tws.tableId,
                                    orderItems =
                                        listOf(
                                            OrderItemDto.CreateOrderItemRequestDto(
                                                productId = product.id,
                                                unitPrice = "5.0",
                                                quantity = 1,
                                                discount = 1.0,
                                            ),
                                        ),
                                ),
                            employeeId = manager.id.toString(),
                            deviceId = deviceId,
                            actorCapabilities = emptySet(),
                        )
                    }

                assertEquals(
                    terminalClientId,
                    db.orderTerminalClientId(response.orderId),
                    "order.terminal must be set to the terminal resolved via deviceId at creation",
                )
            },
        ) { _, _ -> }
}
