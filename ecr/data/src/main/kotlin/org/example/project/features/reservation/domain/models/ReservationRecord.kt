package org.example.project.features.reservation.domain.models

import kotlinx.datetime.LocalDate
import kotlinx.datetime.LocalDateTime
import kotlinx.datetime.LocalTime
import org.example.project.core.domain.enums.reservation.ReservationStatus
import java.util.UUID

/** A `reservations` row. */
data class ReservationRecord(
    val id: Long,
    val customerId: UUID?,
    val guestName: String,
    val guestPhone: String?,
    val partySize: Int,
    val reservationDate: LocalDate,
    val reservationTime: LocalTime,
    val durationMinutes: Int?,
    val status: ReservationStatus,
    val notes: String?,
    val createdBy: UUID,
    val updatedBy: UUID?,
    val createdAt: LocalDateTime,
    val updatedAt: LocalDateTime,
    val tableGroups: Int,
    val maxTablesPerGroup: Int?,
    val locationPreference: String?,
)
