/**
 * Order entity to DTO mapping functions.
 *
 * Provides conversion methods for Order entities and records to their corresponding DTOs
 * for API responses and data transfer operations.
 *
 * @since 1.0.0
 * @author Generated with Claude Code
 */
package org.example.project.features.order.mapper

import org.example.project.core.domain.dto.order.OrderDto
import org.example.project.features.order.domain.models.OrderRecord
import org.example.project.utils.formatter.formatDecimal
import org.example.project.utils.toBigDecimal

/**
 * Converts an order record to OrderResponseDto: [employeeNumber] is the placing employee's number, [items] the
 * order's lines (grouped here), [tseQr] the TSE QR content or null.
 */
fun OrderRecord.toOrderResponseDto(
    employeeNumber: String,
    items: List<OrderLineView>,
    tseQr: String?,
): OrderDto.OrderResponseDto =
    OrderDto.OrderResponseDto(
        orderId = this.id,
        orderNumber = this.orderNumber,
        employeeId = employeeNumber,
        tableNumber = this.tableNumber,
        orderTime = this.orderTime.toString(),
        orderTotal = formatDecimal(this.orderTotal.toBigDecimal()),
        tseTransaction = tseQr,
        orderItems = items.toGroupedOrderItemResponseDto(),
    )
