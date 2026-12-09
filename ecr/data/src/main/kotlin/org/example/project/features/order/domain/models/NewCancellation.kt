package org.example.project.features.order.domain.models

import java.util.UUID

/**
 * A `cancellation` row to insert: order line [orderItemId] cancelled by [employeeId] (the `user_mapping_id`
 * column), with the [reason] given. Every row of one cancel call carries the same [batchId]: the call signs them
 * as one Vorgang, and the export emits them as one.
 */
data class NewCancellation(
    val orderItemId: Long,
    val reason: String?,
    val employeeId: UUID,
    val isTraining: Boolean,
    val batchId: String,
)
