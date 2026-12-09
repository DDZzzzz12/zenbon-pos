package org.example.project.features.order.domain.models

import org.example.project.core.domain.dto.order.OrderDto
import org.example.project.core.domain.enums.auth.Capability

/**
 * One order create as the caller asked for it: the [request], the employee it is registered under, the device it
 * came from, what the acting principal holds for this request ([actorCapabilities], as the route gate resolved
 * it) and whether a `ProductType.VOUCHER` line is allowed ([allowVoucherProduct], only the table-session voucher
 * sale).
 */
data class OrderCreateCall(
    val request: OrderDto.CreateOrderRequestDto,
    val employeeId: String,
    val deviceId: String,
    val actorCapabilities: Set<Capability>,
    val allowVoucherProduct: Boolean,
)
