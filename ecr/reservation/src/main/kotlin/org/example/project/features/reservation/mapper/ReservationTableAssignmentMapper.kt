package org.example.project.features.reservation.mapper

import org.example.project.core.domain.dto.reservation.ReservationDto
import org.example.project.features.reservation.domain.models.ReservationTableAssignmentRecord
import org.example.project.features.table.domain.models.ReservableTableRecord

/** The DTO of [this] assignment of [table] (the assigned `r_table` row). */
fun ReservationTableAssignmentRecord.toAssignmentDto(table: ReservableTableRecord): ReservationDto.AssignmentDto =
    ReservationDto.AssignmentDto(
        tableId = table.id.toString(),
        tableNumber = table.tableNumber,
        seats = table.seats ?: 0,
        groupNumber = this.groupNumber,
        assignedBy = this.assignedBy.toString(),
        assignedAt = this.assignedAt.toString(),
    )
