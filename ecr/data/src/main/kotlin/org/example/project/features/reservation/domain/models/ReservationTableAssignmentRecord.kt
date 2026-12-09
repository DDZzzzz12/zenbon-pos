package org.example.project.features.reservation.domain.models

import kotlinx.datetime.LocalDateTime
import java.util.UUID

/** A `reservation_table_assignments` row: one table of one reservation's seating group. */
data class ReservationTableAssignmentRecord(
    val id: Long,
    val reservationId: Long,
    val tableId: Long,
    val groupNumber: Int,
    val assignedBy: UUID,
    val assignedAt: LocalDateTime,
)
