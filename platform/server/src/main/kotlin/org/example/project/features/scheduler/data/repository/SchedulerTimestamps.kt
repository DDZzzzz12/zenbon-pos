package org.example.project.features.scheduler.data.repository

import kotlinx.datetime.LocalDateTime
import kotlinx.datetime.TimeZone
import kotlinx.datetime.toInstant
import kotlinx.datetime.toLocalDateTime
import kotlin.time.Instant as KotlinInstant

// The scheduler tables store UTC wall-clock `timestamp` values at millisecond precision: the same
// conversion the former Exposed repositories used, so rows written before and after the move read alike.

/** This instant as a UTC wall-clock time, truncated to milliseconds. */
internal fun java.time.Instant.toUtcDateTime(): LocalDateTime = KotlinInstant.fromEpochMilliseconds(toEpochMilli()).toLocalDateTime(TimeZone.UTC)

/** This UTC wall-clock time as an instant, truncated to milliseconds. */
internal fun LocalDateTime.toUtcInstant(): java.time.Instant = java.time.Instant.ofEpochMilli(toInstant(TimeZone.UTC).toEpochMilliseconds())
