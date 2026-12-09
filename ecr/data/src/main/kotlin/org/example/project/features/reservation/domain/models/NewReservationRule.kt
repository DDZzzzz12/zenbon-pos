package org.example.project.features.reservation.domain.models

import kotlinx.datetime.LocalDate
import kotlinx.datetime.LocalTime
import org.example.project.core.domain.enums.reservation.ReservationRuleType

/** What a rule create needs; the repository adds the id and `created_at`. */
data class NewReservationRule(
    val ruleDate: LocalDate,
    val ruleType: ReservationRuleType,
    val durationMinutes: Int?,
    val timeSlots: String?,
    val startTime: LocalTime?,
    val endTime: LocalTime?,
)
