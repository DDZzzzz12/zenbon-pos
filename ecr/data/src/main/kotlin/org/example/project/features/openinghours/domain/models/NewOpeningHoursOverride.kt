package org.example.project.features.openinghours.domain.models

import kotlinx.datetime.LocalDate
import kotlinx.datetime.LocalTime

/** An override to insert; the repository stamps `created_at`. */
data class NewOpeningHoursOverride(
    val date: LocalDate,
    val openTime: LocalTime?,
    val closeTime: LocalTime?,
    val isClosed: Boolean,
    val reason: String?,
    val shopId: Long,
)
