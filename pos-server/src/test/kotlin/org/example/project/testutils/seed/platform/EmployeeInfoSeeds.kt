package org.example.project.testutils.seed.platform

import kotlinx.datetime.LocalDateTime
import org.example.project.testutils.seed.TestSeed
import java.util.UUID

/**
 * A personnel record for employee [employeeId] with only its names and stamps, linked over `employees.info_id` — the
 * row pair the statistics tests wrote with `EmployeeInfoTable.insert` and `EmployeeTable.update` (step 5 S4g). Both
 * timestamps are [stamp], so a response that carries them stays deterministic. The record's id.
 */
fun TestSeed.linkedEmployeeInfo(
    employeeId: UUID,
    first: String,
    last: String,
    stamp: LocalDateTime,
): Long {
    val infoId =
        rows.insert(
            "employee_info",
            "employee_id" to employeeId,
            "first_name" to first,
            "last_name" to last,
            "created_at" to stamp,
            "updated_at" to stamp,
        )
    check(rows.update("employees", mapOf("info_id" to infoId), mapOf("employee_id" to employeeId)) == 1L) { "no employee $employeeId" }
    return infoId
}
