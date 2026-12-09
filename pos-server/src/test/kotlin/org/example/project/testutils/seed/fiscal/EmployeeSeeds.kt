package org.example.project.testutils.seed.fiscal

import org.example.project.core.domain.enums.employee.EmployeeRole
import org.example.project.features.employee.domain.models.EmployeeRecord
import org.example.project.testutils.seed.TestSeed

/**
 * `TestData.createInactiveEmployee`: a TERMINAL_DEVICE employee whose employment status is INACTIVE. The repository
 * creates employees ACTIVE, so the status is then set by the row builder (step 5 S4d).
 */
fun TestSeed.inactiveEmployee(
    employeeNumber: String = "INA001",
    username: String = "inactive",
): EmployeeRecord {
    val created = employee(EmployeeRole.TERMINAL_DEVICE, employeeNumber, username)
    rows.update("employees", set = mapOf("employment_status" to "INACTIVE"), where = mapOf("employee_id" to created.id))
    return created
}
