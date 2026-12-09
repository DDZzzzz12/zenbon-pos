package org.example.project.features.order

import kotlinx.coroutines.runBlocking
import org.example.project.core.auth.PriceAuthority
import org.example.project.core.domain.dto.order.OrderDto
import org.example.project.core.domain.dto.order.OrderItemDto
import org.example.project.features.order.domain.service.OrderService
import org.example.project.testutils.seed.decimal
import org.example.project.testutils.seed.terminal
import org.example.project.testutils.seed.testDbApp
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import org.koin.core.context.GlobalContext
import java.math.BigDecimal
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * TSER-5 / INV-F7: `finalPrice = (unitPrice + extrasDelta) * discount` must be normalized to
 * scale 2 at creation. A scale-4 residue (e.g. x.xx50) makes the signed Kassenbeleg buckets
 * (truncating per Anhang I) fall a cent below the payment sum, and the HALF_UP-printed Beleg
 * disagrees with the signed bucket. Fixing at the source (2dp) keeps buckets, VAT split and
 * print all in agreement to the cent. On TestDb (step 5 S4e).
 */
@Tag("testdb")
@DisplayName("Order finalPrice is stored at scale 2 (TSER-5)")
class OrderFinalPriceScaleTest {
    @Test
    fun `half-off 9_99 item stores finalPrice 5_00 at scale 2, not 4_9950`() =
        testDbApp(
            setupData = { db ->
                val seed = db.seed
                val manager = seed.manager(employeeNumber = "FPS_MGR", username = "fps_mgr")
                val category = seed.category("FPS_Cat")
                val product = seed.product(category.id, "FPS_Prod", "FPS_P", "9.9900")
                seed.defaultVatRates()
                val tws = seed.tableWithSession("FPS_TBL")
                val deviceId = "fps-device"
                seed.terminal(deviceId, "FPS-CLIENT")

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
                                                unitPrice = "9.99",
                                                quantity = 1,
                                                discount = 0.5,
                                            ),
                                        ),
                                ),
                            employeeId = manager.id.toString(),
                            deviceId = deviceId,
                            actorCapabilities = setOf(PriceAuthority.STEEP_DISCOUNT_AUTHORITY),
                        )
                    }

                val finalPrice =
                    db.sql
                        .rows("SELECT final_price FROM t_order_item WHERE orders_id = ?", response.orderId)
                        .single()
                        .decimal("final_price")

                // (9.9900 * 0.50) = 4.9950 pre-fix (a half-cent residue); normalized to 5.0000 at
                // creation. The column is DECIMAL(19,4), so read-back scale is always 4 — the fix is
                // proven by the STORED VALUE carrying no sub-cent part: stripTrailingZeros().scale()
                // is 0 for 5.0000 but 3 for the pre-fix 4.9950.
                assertTrue(
                    finalPrice.stripTrailingZeros().scale() <= 2,
                    "finalPrice must carry no sub-cent residue, was $finalPrice",
                )
                assertEquals(0, BigDecimal("5.00").compareTo(finalPrice), "9.99 * 0.5 rounds HALF_UP to 5.00")
            },
        ) { _, _ -> }
}
