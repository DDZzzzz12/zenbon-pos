package org.example.project.features.table.domain.models

import org.example.project.core.domain.enums.rTable.TableStatus

/**
 * The writable columns of an `r_table` row; an update writes all of them. The session pointer, `is_active` and
 * `is_system` are not among them: the session lifecycle, [deactivation][org.example.project.features.table.domain.repository.RTableRepository.deactivate]
 * and [markSystem][org.example.project.features.table.domain.repository.RTableRepository.markSystem] own those.
 */
data class RTableValues(
    val tableNumber: String,
    val seats: Int?,
    val locationTypeId: Long,
    val tableStatus: TableStatus,
    val positionX: Float?,
    val positionY: Float?,
    val rotation: Float?,
    val width: Float?,
    val height: Float?,
    val assignmentPriority: Int,
)
