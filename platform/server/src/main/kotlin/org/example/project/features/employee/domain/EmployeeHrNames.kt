package org.example.project.features.employee.domain

import org.example.project.core.domain.enums.auth.Capability

/**
 * Who may see an employee's HR name (first + last name from `employee_info`).
 *
 * The name itself is looked up in one query by `EmployeeInfoRepository.displayNamesByEmployeeIds`, the single lookup
 * behind the staff directory's `displayName` (FO-31) and the statistics operator rollups' `displayName`. Employees
 * without a personnel record, or with a blank one, are absent from its result: the caller decides the fallback
 * (usually the username, see `TerminalEmployee.displayName`).
 *
 * The name is personnel data, so it is shown only to a caller who may read the personnel record:
 * [visibleTo] is that one rule, for every path that hands a name out.
 */
object EmployeeHrNames {
    /**
     * Whether a caller holding [capabilities] may see HR names: `EMPLOYEE_READ`, the capability that
     * reads a colleague's record. Everyone else sees the username.
     */
    fun visibleTo(capabilities: Set<Capability>): Boolean = Capability.EMPLOYEE_READ in capabilities
}
