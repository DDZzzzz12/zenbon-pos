package org.example.project.features.reservation.domain.models

import kotlinx.datetime.LocalDate
import kotlinx.datetime.LocalDateTime
import kotlinx.datetime.LocalTime
import org.example.project.core.domain.enums.reservation.ReservationRuleType

/** A `reservation_rules` row. [timeSlots] is the JSON text of the slot list, stored as is. */
data class ReservationRuleRecord(
    val id: Long,
    val ruleDate: LocalDate,
    val ruleType: ReservationRuleType,
    val durationMinutes: Int?,
    val timeSlots: String?,
    val startTime: LocalTime?,
    val endTime: LocalTime?,
    val createdAt: LocalDateTime,
)
