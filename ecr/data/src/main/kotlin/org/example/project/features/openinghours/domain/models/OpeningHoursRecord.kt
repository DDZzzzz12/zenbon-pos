package org.example.project.features.openinghours.domain.models

import kotlinx.datetime.LocalDateTime
import kotlinx.datetime.LocalTime

/** One weekly opening-hours slot as stored. [dayOfWeek] is `DayOfWeek.ordinal` (Monday = 0). */
data class OpeningHoursRecord(
    val id: Long,
    val dayOfWeek: Int,
    val openTime: LocalTime,
    val closeTime: LocalTime,
    val isClosed: Boolean,
    val shopId: Long,
    val createdAt: LocalDateTime,
)
