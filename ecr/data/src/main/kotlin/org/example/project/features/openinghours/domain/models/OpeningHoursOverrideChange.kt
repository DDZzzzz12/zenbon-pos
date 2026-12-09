package org.example.project.features.openinghours.domain.models

import kotlinx.datetime.LocalTime

/** The merged values of an override update, written whole; date, shop and creation time are never changed. */
data class OpeningHoursOverrideChange(
    val openTime: LocalTime?,
    val closeTime: LocalTime?,
    val isClosed: Boolean,
    val reason: String?,
)
