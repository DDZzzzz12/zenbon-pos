package org.example.project.features.openinghours.domain.models

import kotlinx.datetime.LocalTime

/** A weekly slot to insert; the repository stamps `created_at`. */
data class NewOpeningHoursSlot(
    val dayOfWeek: Int,
    val openTime: LocalTime,
    val closeTime: LocalTime,
    val isClosed: Boolean,
    val shopId: Long,
)
