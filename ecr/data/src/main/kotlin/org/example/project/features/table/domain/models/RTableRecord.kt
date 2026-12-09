package org.example.project.features.table.domain.models

import kotlinx.datetime.LocalDateTime
import org.example.project.core.domain.enums.rTable.TableStatus

/**
 * A stored restaurant table: the `r_table` row with its location type's names and flags and the session it
 * points at.
 *
 * [updatedAt] is the column `created_at`, the sync stamp: create, update and position writes set it; status
 * and session changes do not. [currentSession] is the session `current_table_session_id` points at, reported
 * even when it is completed.
 */
data class RTableRecord(
    val id: Long,
    val tableNumber: String,
    val seats: Int?,
    val locationTypeId: Long,
    val locationTypeName: String,
    val locationTypeEnglishName: String,
    val locationTypeChineseName: String,
    val isVirtual: Boolean,
    val isTakeaway: Boolean,
    val tableStatus: TableStatus,
    val updatedAt: LocalDateTime,
    val currentSession: RTableSessionRef?,
    val positionX: Float?,
    val positionY: Float?,
    val rotation: Float?,
    val width: Float?,
    val height: Float?,
    val isActive: Boolean,
    val assignmentPriority: Int,
    val isSystem: Boolean,
)
