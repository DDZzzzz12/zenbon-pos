package org.example.project.features.employee.domain.models

import kotlinx.datetime.LocalDateTime
import java.util.UUID

/** One shift of an employee's weekly schedule. [dayOfWeek] is 1 = Monday; times are "HH:MM". */
data class WorkScheduleRecord(
    val id: UUID,
    val employeeId: UUID,
    val dayOfWeek: Int,
    val startTime: String,
    val endTime: String,
    val breakDuration: Int,
    val createdAt: LocalDateTime,
    val updatedAt: LocalDateTime,
)
