package org.example.project.features.order.domain.models

import org.example.project.core.domain.dto.order.OrderDto
import org.example.project.core.domain.dto.websocket.NotificationDto
import org.example.project.features.bill.domain.service.SaleSigningRequest

/**
 * An order its transaction wrote, with everything that happens after the commit: the [response], the AVBestellung
 * to sign ([signing]), the kitchen tickets ([printJobs], printed for a takeaway table when [takeAway]), whether the
 * transaction ran the rotation pick ([rotated], so the new "next" is published) and the table [card] to send.
 */
data class PreparedOrder(
    val response: OrderDto.OrderResponseDto,
    val orderId: Long,
    val orderNumber: String,
    val signing: SaleSigningRequest,
    val printJobs: List<OrderPrintJob>,
    val takeAway: Boolean,
    val rotated: Boolean,
    val card: NotificationDto.TableStatusUpdateDto,
)
