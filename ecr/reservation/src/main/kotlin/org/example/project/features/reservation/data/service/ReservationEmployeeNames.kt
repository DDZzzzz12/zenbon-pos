package org.example.project.features.reservation.data.service

import org.example.project.features.employee.domain.repository.EmployeeInfoRepository
import org.example.project.features.employee.domain.repository.EmployeeRepository
import java.util.UUID

/**
 * Display names of the employees a reservation response names (`createdByName`), looked up once per distinct
 * id of a response list. Runs on the caller's transaction.
 *
 * A name is the personnel record's "first last" (over `employees.info_id`), else the username: what
 * `Employee.fullName` gave.
 */
class ReservationEmployeeNames(
    private val employees: EmployeeRepository,
    private val infos: EmployeeInfoRepository,
) {
    /** The name per id; an unknown id is absent. */
    fun namesOf(ids: Collection<UUID>): Map<UUID, String> =
        ids
            .distinct()
            .mapNotNull { id -> employees.getEmployeeById(id)?.let { record -> id to nameOf(record.infoId, record.username) } }
            .toMap()

    private fun nameOf(
        infoId: Int?,
        username: String,
    ): String = infoId?.let(infos::getEmployeeInfoById)?.fullName ?: username
}
