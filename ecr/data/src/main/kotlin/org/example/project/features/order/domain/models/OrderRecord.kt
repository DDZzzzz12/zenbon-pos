package org.example.project.features.order.domain.models

import kotlinx.datetime.LocalDateTime
import org.example.project.core.domain.enums.order.OrderStatus
import org.example.project.core.domain.enums.tse.TseSigningStatus
import org.example.project.money.Decimal
import java.util.UUID

/**
 * A `t_order` row as the repository returns it, with its table's number (joined through the session).
 * [employeeId] placed the order; [terminalId] is the till it came from (DSFinV-K `posTerminalId`), if known; [zBonId] is
 * the closing that took it in, null while it is in none.
 */
data class OrderRecord(
    val id: Long,
    val orderNumber: String,
    val employeeId: UUID,
    val tableSessionId: Long,
    val tableNumber: String,
    val orderStatus: OrderStatus,
    val orderTime: LocalDateTime,
    val orderTotal: Decimal,
    val tseTransactionId: Long?,
    val tseSigningStatus: TseSigningStatus,
    val isTraining: Boolean,
    val terminalId: Long?,
    val zBonId: Long?,
)
