package org.example.project.features.reservation.domain.models

import kotlinx.datetime.LocalDate
import kotlinx.datetime.LocalTime
import java.util.UUID

/** A reservation to insert; it is stored with status `CONFIRMED` and `created_at = updated_at = now`. */
data class NewReservation(
    val customerId: UUID?,
    val guestName: String,
    val guestPhone: String?,
    val partySize: Int,
    val reservationDate: LocalDate,
    val reservationTime: LocalTime,
    val durationMinutes: Int?,
    val notes: String?,
    val createdBy: UUID,
    val tableGroups: Int,
    val maxTablesPerGroup: Int?,
    val locationPreference: String?,
)
