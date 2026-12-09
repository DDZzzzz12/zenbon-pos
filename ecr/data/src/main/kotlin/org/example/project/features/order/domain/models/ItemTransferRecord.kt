package org.example.project.features.order.domain.models

import kotlinx.datetime.LocalDateTime
import java.util.UUID

/**
 * An `item_transfer` row: [itemIds] moved by [employeeId] from session [fromSessionId] to [toSessionId] (the
 * `from_table_id`/`to_table_id` columns hold session ids). [itemIds] is the `order_item_ids` list, or the
 * single legacy `order_item_id` of a row written before that column existed.
 */
data class ItemTransferRecord(
    val id: Long,
    val itemIds: List<Long>,
    val employeeId: UUID,
    val fromSessionId: Long,
    val toSessionId: Long,
    val transferTime: LocalDateTime,
    val reason: String?,
)
