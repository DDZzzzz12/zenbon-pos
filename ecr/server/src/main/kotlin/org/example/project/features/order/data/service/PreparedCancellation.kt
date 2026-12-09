package org.example.project.features.order.data.service

import org.example.project.core.domain.dto.order.OrderItemDto
import org.example.project.core.domain.dto.websocket.NotificationDto
import org.example.project.features.bill.domain.service.SaleSigningRequest

/**
 * What a committed cancel hands on to the work after the commit: the [result] the caller gets, the [signing] of
 * the whole batch (ONE Bestellung-V1 payload over every cancelled line, referenced by [batchId]), the lines it
 * cancelled ([itemIds], which a FAIL-mode revert re-opens) and the table [card] to send.
 */
internal data class PreparedCancellation(
    val result: OrderItemDto.OrderItemOperationResultDto,
    val signing: SaleSigningRequest,
    val batchId: String,
    val itemIds: List<Long>,
    val card: NotificationDto.TableStatusUpdateDto,
)
