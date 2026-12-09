package org.example.project.features.employee.domain.models

import kotlinx.datetime.LocalDateTime
import org.example.project.core.domain.enums.employee.EmployeeRole
import org.example.project.core.domain.enums.employee.EmploymentStatus
import java.util.UUID

/**
 * One `employees` row, with the personnel record's name joined in.
 *
 * [infoFirstName]/[infoLastName] come from `employee_info` over `employees.info_id`, the side the
 * `Employee.employeeInfo` DAO property traverses, so [fullName] and [hasEmployeeInfo] give the answers
 * that property gives. [role] is read leniently (`EmployeeRole.getRole`: a legacy or unknown stored value
 * reads as TERMINAL_DEVICE); the stored string itself is not carried.
 *
 * [toString] masks [passwordHash], [pin] and the free-text [notes], so a record interpolated into a log line or an exception
 * message never carries any of them.
 */
data class EmployeeRecord(
    val id: UUID,
    val username: String,
    val passwordHash: String,
    val employeeNumber: String,
    val employmentStatus: EmploymentStatus,
    val infoId: Int?,
    val role: EmployeeRole,
    val pin: String?,
    val createdAt: LocalDateTime,
    val updatedAt: LocalDateTime,
    val lastLogin: LocalDateTime?,
    val notes: String?,
    val languagePreference: String,
    val trainingMode: Boolean,
    val defaultCostCenterId: UUID?,
    val personnelNumber: String?,
    val inRotationPool: Boolean,
    val infoFirstName: String?,
    val infoLastName: String?,
) {
    val isActive: Boolean
        get() = employmentStatus == EmploymentStatus.ACTIVE

    val hasEmployeeInfo: Boolean
        get() = infoId != null

    /**
     * The personnel record's "first last" (unblanked, as `EmployeeInfo.fullName`), else the username. The record is
     * present when its names were read: `first_name` is NOT NULL, so a null [infoFirstName] means no `employee_info`
     * row, including an [infoId] that points at a deleted one, which gives the username rather than "null null".
     */
    val fullName: String
        get() = if (infoFirstName != null) "$infoFirstName $infoLastName" else username

    fun isManager(): Boolean = role == EmployeeRole.MANAGER

    fun isAdmin(): Boolean = role == EmployeeRole.ADMIN

    override fun toString(): String =
        "EmployeeRecord(id=$id, username=$username, passwordHash=$MASK, employeeNumber=$employeeNumber, " +
            "employmentStatus=$employmentStatus, infoId=$infoId, role=$role, pin=$MASK, " +
            "createdAt=$createdAt, updatedAt=$updatedAt, lastLogin=$lastLogin, notes=$MASK, " +
            "languagePreference=$languagePreference, trainingMode=$trainingMode, " +
            "defaultCostCenterId=$defaultCostCenterId, personnelNumber=$personnelNumber, " +
            "inRotationPool=$inRotationPool, infoFirstName=$infoFirstName, infoLastName=$infoLastName)"

    private companion object {
        const val MASK = "***"
    }
}
