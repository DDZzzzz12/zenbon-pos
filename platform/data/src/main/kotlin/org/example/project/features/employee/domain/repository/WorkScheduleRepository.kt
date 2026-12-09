package org.example.project.features.employee.domain.repository

import org.example.project.features.employee.domain.models.WorkScheduleRecord
import java.util.UUID

interface WorkScheduleRepository {
    fun findByEmployeeId(employeeId: UUID): List<WorkScheduleRecord>

    fun findByEmployeeIdAndDay(
        employeeId: UUID,
        dayOfWeek: Int,
    ): List<WorkScheduleRecord>

    fun create(
        employeeId: UUID,
        dayOfWeek: Int,
        startTime: String,
        endTime: String,
        breakDuration: Int,
    ): WorkScheduleRecord

    fun deleteByEmployeeIdAndDay(
        employeeId: UUID,
        dayOfWeek: Int,
    )

    fun deleteAllByEmployeeId(employeeId: UUID)
}
