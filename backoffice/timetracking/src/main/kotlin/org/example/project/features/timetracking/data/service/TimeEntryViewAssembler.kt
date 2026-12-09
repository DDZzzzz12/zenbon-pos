package org.example.project.features.timetracking.data.service

import org.example.project.features.employee.domain.repository.EmployeeRepository
import org.example.project.features.timetracking.domain.models.TimeEntryRecord
import org.example.project.features.timetracking.domain.repository.CostCenterRepository
import org.example.project.features.timetracking.domain.repository.TimeBreakRepository
import org.example.project.features.timetracking.mapper.TimeEntryView

/**
 * Builds [TimeEntryView]s for the services: one batched break query for all entries, one employee lookup
 * per distinct employee and one cost-center lookup per distinct cost center. Runs inside the caller's
 * transaction and opens none.
 *
 * Employees and cost centers are read through their own repositories (the
 * employee slice owns those tables); the employee and cost center an entry references exist by foreign key.
 */
class TimeEntryViewAssembler(
    private val timeBreakRepository: TimeBreakRepository,
    private val employeeRepository: EmployeeRepository,
    private val costCenterRepository: CostCenterRepository,
) {
    fun views(entries: List<TimeEntryRecord>): List<TimeEntryView> {
        if (entries.isEmpty()) return emptyList()
        val breaks = timeBreakRepository.findByEntryIds(entries.map { it.id })
        val employees =
            entries.map { it.employeeId }.distinct().associateWith { id ->
                checkNotNull(employeeRepository.getEmployeeById(id)) { "time entry references missing employee $id" }
            }
        val costCenters =
            entries.mapNotNull { it.costCenterId }.distinct().associateWith { id -> costCenterRepository.findById(id) }
        return entries.map { entry ->
            val employee = employees.getValue(entry.employeeId)
            val costCenter = entry.costCenterId?.let { costCenters[it] }
            TimeEntryView(
                entry = entry,
                breaks = breaks[entry.id].orEmpty(),
                employeeName = employee.fullName,
                employeeNumber = employee.employeeNumber,
                costCenterCode = costCenter?.code,
                costCenterName = costCenter?.name,
            )
        }
    }

    fun view(entry: TimeEntryRecord): TimeEntryView = views(listOf(entry)).single()
}
