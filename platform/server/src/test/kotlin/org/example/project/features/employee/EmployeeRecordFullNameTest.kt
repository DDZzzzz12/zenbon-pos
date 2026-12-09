package org.example.project.features.employee

import kotlinx.datetime.LocalDateTime
import org.example.project.core.domain.enums.employee.EmployeeRole
import org.example.project.core.domain.enums.employee.EmploymentStatus
import org.example.project.features.employee.domain.models.EmployeeRecord
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test
import java.util.UUID
import kotlin.test.assertEquals

/** Follow-up 15: [EmployeeRecord.fullName] never renders "null null" for an `info_id` whose row is gone. */
@DisplayName("EmployeeRecord.fullName")
class EmployeeRecordFullNameTest {
    @Test
    fun `a personnel record gives first and last name`() {
        assertEquals("Erika Muster", record(infoId = 7, first = "Erika", last = "Muster").fullName)
    }

    @Test
    fun `no personnel record gives the username`() {
        assertEquals("kasse1", record(infoId = null, first = null, last = null).fullName)
    }

    @Test
    fun `an info_id pointing at a deleted record gives the username`() {
        assertEquals("kasse1", record(infoId = 7, first = null, last = null).fullName)
    }

    private fun record(
        infoId: Int?,
        first: String?,
        last: String?,
    ) = EmployeeRecord(
        id = UUID.fromString("00000000-0000-0000-0000-000000000015"),
        username = "kasse1",
        passwordHash = "x",
        employeeNumber = "E1",
        employmentStatus = EmploymentStatus.ACTIVE,
        infoId = infoId,
        role = EmployeeRole.CASHIER,
        pin = null,
        createdAt = CLOCK,
        updatedAt = CLOCK,
        lastLogin = null,
        notes = null,
        languagePreference = "de",
        trainingMode = false,
        defaultCostCenterId = null,
        personnelNumber = null,
        inRotationPool = true,
        infoFirstName = first,
        infoLastName = last,
    )

    private companion object {
        val CLOCK = LocalDateTime(2026, 11, 20, 12, 0)
    }
}
