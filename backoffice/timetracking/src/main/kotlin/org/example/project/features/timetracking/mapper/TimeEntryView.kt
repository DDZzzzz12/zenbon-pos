package org.example.project.features.timetracking.mapper

import org.example.project.features.timetracking.domain.models.TimeBreakRecord
import org.example.project.features.timetracking.domain.models.TimeEntryRecord

/**
 * A time entry with what its DTOs show besides the row: its breaks (ordered by start), the employee's
 * name and number and the cost center's code and name. Assembled by the services from batched reads, so
 * no mapper loads anything.
 */
data class TimeEntryView(
    val entry: TimeEntryRecord,
    val breaks: List<TimeBreakRecord>,
    val employeeName: String,
    val employeeNumber: String,
    val costCenterCode: String?,
    val costCenterName: String?,
)
