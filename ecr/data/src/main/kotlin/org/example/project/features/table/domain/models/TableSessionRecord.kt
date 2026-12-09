package org.example.project.features.table.domain.models

import kotlinx.datetime.LocalDateTime
import java.util.UUID

/**
 * A `table_session` row as the repository returns it, with its table's number (joined). [employeeId] is the
 * session owner; [customerId], [deliveryAddressId] and [deliveryPhoneNumber] are the assigned customer, if any.
 */
data class TableSessionRecord(
    val id: Long,
    val tableId: Long,
    val tableNumber: String,
    val employeeId: UUID,
    val startTime: LocalDateTime,
    val endTime: LocalDateTime?,
    val completed: Boolean,
    val zBonId: Long?,
    val note: String?,
    val sessionType: String,
    val isTraining: Boolean,
    val delivery: Boolean,
    val customerId: UUID?,
    val deliveryAddressId: UUID?,
    val deliveryPhoneNumber: String?,
)
