package org.example.project.features.reservation.domain.models

import kotlinx.datetime.LocalDate
import kotlinx.datetime.LocalTime
import org.example.project.core.domain.enums.reservation.ReservationStatus
import java.util.UUID

/**
 * The mutable columns of a reservation, already merged onto the stored row by the service: written whole
 * (a null clears the column). The repository stamps `updated_at`.
 */
data class ReservationChange(
    val customerId: UUID?,
    val guestName: String,
    val guestPhone: String?,
    val partySize: Int,
    val reservationDate: LocalDate,
    val reservationTime: LocalTime,
    val durationMinutes: Int?,
    val notes: String?,
    val status: ReservationStatus,
    val updatedBy: UUID?,
    val tableGroups: Int,
    val maxTablesPerGroup: Int?,
    val locationPreference: String?,
)
