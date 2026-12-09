package org.example.project.features.order.domain.models

import kotlinx.datetime.LocalDateTime
import org.example.project.core.domain.enums.tse.TseSigningStatus
import java.util.UUID

/**
 * A `cancellation` row: order line [orderItemId] cancelled by [employeeId] (the `user_mapping_id` column).
 * [batchId] groups the lines one cancel call signed together; [zBonId] is the closing that took it in, null while it is
 * in none; [tseTransactionId] is the TSE transaction it was signed under, null while unsigned.
 */
data class CancellationRecord(
    val id: Long,
    val orderItemId: Long,
    val reason: String?,
    val employeeId: UUID,
    val createdAt: LocalDateTime,
    val tseSigningStatus: TseSigningStatus,
    val isTraining: Boolean,
    val batchId: String?,
    val zBonId: Long?,
    val tseTransactionId: Long?,
)
