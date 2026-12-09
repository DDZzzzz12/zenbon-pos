package org.example.project.features.table.domain.service

import org.example.project.features.employee.domain.models.EmployeeRecord

/**
 * Who asks to open a table session, and what they asked for.
 *
 * @property acting the employee the request runs under (a person, or an order station's terminal account).
 * @property forEmployeeNumber the owner the caller named, if any.
 * @property expectedNextEmployeeId the rotation's next employee as the till showed it; feeds only
 *   `OwnerDecision.rotationShifted`, never a refusal.
 */
data class OwnerRequest(
    val acting: EmployeeRecord,
    val forEmployeeNumber: String? = null,
    val expectedNextEmployeeId: String? = null,
)
