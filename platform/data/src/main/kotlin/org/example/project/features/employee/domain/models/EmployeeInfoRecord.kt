package org.example.project.features.employee.domain.models

import kotlinx.datetime.LocalDate
import kotlinx.datetime.LocalDateTime
import org.example.project.core.domain.enums.employee.ContractedHoursPeriod
import org.example.project.money.Decimal
import java.util.UUID

/**
 * One `employee_info` row: an employee's personnel record.
 *
 * [employeeId] is the authoritative, unique link to the employee. [hourlyRate], [salary] and
 * [contractedHours] are read at the column scale (2), so `12.5` reads back as `12.50`.
 * [contractedHoursPeriod] is read strictly (`valueOf`): an unknown stored value is a broken row.
 *
 * [toString] masks the personal data — pay ([hourlyRate], [salary]), [dateOfBirth], the home address
 * ([street], [city], [state], [zipCode], [country]) and the private contact details ([email],
 * [phoneNumber]) — so a record interpolated into a log line or an exception message never carries them.
 */
data class EmployeeInfoRecord(
    val id: Int,
    val employeeId: UUID,
    val firstName: String,
    val lastName: String,
    val email: String?,
    val phoneNumber: String?,
    val dateOfBirth: LocalDate?,
    val street: String?,
    val city: String?,
    val state: String?,
    val zipCode: String?,
    val country: String?,
    val hireDate: LocalDate?,
    val jobTitle: String?,
    val hourlyRate: Decimal?,
    val salary: Decimal?,
    val contractedHours: Decimal?,
    val contractedHoursPeriod: ContractedHoursPeriod?,
    val createdAt: LocalDateTime,
    val updatedAt: LocalDateTime,
) {
    /**
     * Contracted hours normalised to a week (approximate, for display only). A ratio, not money, so a
     * `Double` is fine here; MONTHLY hours are divided by 52/12 weeks per month.
     */
    val contractedWeeklyHours: Double?
        get() {
            val hours = contractedHours?.toDoubleLossy() ?: return null
            return when (contractedHoursPeriod) {
                ContractedHoursPeriod.MONTHLY -> hours / (WEEKS_PER_YEAR / MONTHS_PER_YEAR)
                else -> hours
            }
        }

    /** "first last", unblanked, as `EmployeeInfo.fullName`. */
    val fullName: String
        get() = "$firstName $lastName"

    override fun toString(): String =
        "EmployeeInfoRecord(id=$id, employeeId=$employeeId, firstName=$firstName, lastName=$lastName, " +
            "email=$MASK, phoneNumber=$MASK, dateOfBirth=$MASK, street=$MASK, city=$MASK, state=$MASK, " +
            "zipCode=$MASK, country=$MASK, hireDate=$hireDate, jobTitle=$jobTitle, hourlyRate=$MASK, " +
            "salary=$MASK, contractedHours=$contractedHours, contractedHoursPeriod=$contractedHoursPeriod, " +
            "createdAt=$createdAt, updatedAt=$updatedAt)"

    private companion object {
        const val MASK = "***"
        const val WEEKS_PER_YEAR = 52.0
        const val MONTHS_PER_YEAR = 12.0
    }
}
