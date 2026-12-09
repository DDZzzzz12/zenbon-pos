package org.example.project.features.reservation.domain.models

import kotlinx.datetime.LocalTime
import org.example.project.core.domain.enums.reservation.ReservationRuleType

/** The merged values of a rule update, written whole: a null clears its column. `rule_date` and `created_at` never change. */
data class ReservationRuleChange(
    val ruleType: ReservationRuleType,
    val durationMinutes: Int?,
    val timeSlots: String?,
    val startTime: LocalTime?,
    val endTime: LocalTime?,
)
