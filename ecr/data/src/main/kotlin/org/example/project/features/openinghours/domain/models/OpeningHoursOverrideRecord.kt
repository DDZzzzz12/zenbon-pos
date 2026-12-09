package org.example.project.features.openinghours.domain.models

import kotlinx.datetime.LocalDate
import kotlinx.datetime.LocalDateTime
import kotlinx.datetime.LocalTime

/** A date-specific override of the weekly plan as stored; at most one per date and shop. */
data class OpeningHoursOverrideRecord(
    val id: Long,
    val overrideDate: LocalDate,
    val openTime: LocalTime?,
    val closeTime: LocalTime?,
    val isClosed: Boolean,
    val reason: String?,
    val shopId: Long,
    val createdAt: LocalDateTime,
)
