package org.example.project.features.timetracking.domain.models

import kotlinx.datetime.LocalDate
import kotlinx.datetime.LocalDateTime
import org.example.project.core.domain.enums.timetracking.TimeEntryStatus
import java.util.UUID

/** A time entry row, as the repository returns it (no lazily loaded breaks). */
data class TimeEntryRecord(
    val id: UUID,
    val employeeId: UUID,
    val date: LocalDate,
    val clockIn: LocalDateTime,
    val clockOut: LocalDateTime?,
    val manualEntry: Boolean,
    val costCenterId: UUID?,
    val comment: String?,
    val status: TimeEntryStatus,
    val createdAt: LocalDateTime,
    val updatedAt: LocalDateTime,
)
