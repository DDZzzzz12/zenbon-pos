package org.example.project.features.table.domain.models

/**
 * An `r_table` row with its location type's name and flags, as the reservation checks read it.
 * [virtualOrTakeaway] is the location type's `is_virtual OR is_takeaway`: such a table is never reserved.
 */
data class ReservableTableRecord(
    val id: Long,
    val tableNumber: String,
    val seats: Int?,
    val isActive: Boolean,
    val locationTypeId: Long,
    val locationTypeName: String,
    val virtualOrTakeaway: Boolean,
    val assignmentPriority: Int,
)
