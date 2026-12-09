package org.example.project.features.audit.domain.models

import java.util.UUID

/**
 * The employee an audit row names.
 *
 * @property fullName `"$firstName $lastName"` when the employee has a personnel record (`employee_info`),
 *   else the username: what `Employee.fullName` returns.
 */
data class AuditActor(
    val id: UUID,
    val employeeNumber: String,
    val fullName: String,
)
