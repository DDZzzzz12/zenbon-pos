package org.example.project.features.employee.domain.repository

import org.example.project.core.domain.dto.employee.EmployeeInfoDto
import org.example.project.features.employee.domain.models.EmployeeInfoRecord
import java.util.UUID

/**
 * Repository interface for EmployeeInfo operations.
 *
 * Handles CRUD operations for employee personal and employment information,
 * maintaining separation from core employee authentication data.
 * Returns records; never opens a transaction (the service owns the boundary). Exceptions propagate
 * naturally to the service layer.
 */
interface EmployeeInfoRepository {
    /**
     * Creates new employee information record.
     *
     * Writes both sides of the 1:1: the record (`employee_info.employee_id`) and the back-reference
     * `employees.info_id` that DSFinV-K's BEDIENER_NAME traverses.
     *
     * @param request The employee information data to create
     * @return The created record
     * @throws IllegalArgumentException if [request] does not validate
     * @throws NoSuchElementException if the employee does not exist
     * @throws IllegalStateException if the employee already has a record
     */
    fun createEmployeeInfo(request: EmployeeInfoDto.CreateEmployeeInfoRequestDto): EmployeeInfoRecord

    /**
     * Retrieves employee information by employee info ID.
     *
     * @param employeeInfoId The employee info record ID
     * @return EmployeeInfo or null if not found
     */
    fun getEmployeeInfoById(employeeInfoId: Int): EmployeeInfoRecord?

    /**
     * Retrieves employee information by employee ID.
     *
     * @param employeeId The employee UUID
     * @return EmployeeInfo or null if not found
     */
    fun getEmployeeInfoByEmployeeId(employeeId: UUID): EmployeeInfoRecord?

    /**
     * Updates existing employee information.
     *
     * @param employeeInfoId The employee info record ID to update
     * @param updateData The updated employee information data
     * @return Updated EmployeeInfo or null if not found
     */
    fun updateEmployeeInfo(
        employeeInfoId: Int,
        updateData: EmployeeInfoDto.UpdateEmployeeInfoRequestDto,
    ): EmployeeInfoRecord?

    /**
     * Updates employee information by employee ID.
     *
     * @param employeeId The employee UUID
     * @param updateData The updated employee information data
     * @return Updated EmployeeInfo or null if not found
     */
    fun updateEmployeeInfoByEmployeeId(
        employeeId: UUID,
        updateData: EmployeeInfoDto.UpdateEmployeeInfoRequestDto,
    ): EmployeeInfoRecord?

    /**
     * Deletes employee information record.
     *
     * @param employeeInfoId The employee info record ID to delete
     * @throws NoSuchElementException if not found
     */
    fun deleteEmployeeInfo(employeeInfoId: Int)

    /**
     * Deletes employee information by employee ID.
     *
     * @param employeeId The employee UUID
     * @throws NoSuchElementException if not found
     */
    fun deleteEmployeeInfoByEmployeeId(employeeId: UUID)

    /**
     * Retrieves all employee information records with pagination.
     *
     * @param limit Maximum number of records to return
     * @param offset Number of records to skip
     * @return List of EmployeeInfo records, in id order
     */
    fun getAllEmployeeInfo(
        limit: Int = 50,
        offset: Int = 0,
    ): List<EmployeeInfoRecord>

    /**
     * Searches employee information by name.
     *
     * @param searchTerm Search term to match against first name or last name
     * @param limit Maximum number of records to return
     * @param offset Number of records to skip
     * @return List of matching EmployeeInfo records, in id order
     */
    fun searchEmployeeInfoByName(
        searchTerm: String,
        limit: Int = 50,
        offset: Int = 0,
        includeInactive: Boolean = false,
    ): List<EmployeeInfoRecord>

    /**
     * Checks if employee information exists for a given employee ID.
     *
     * @param employeeId The employee UUID to check
     * @return true if employee info exists, false otherwise
     */
    fun employeeInfoExists(employeeId: UUID): Boolean

    /**
     * Gets employee information count for statistics.
     *
     * @return Total number of employee info records
     */
    fun getEmployeeInfoCount(): Long

    /**
     * The HR name ("first last", blank parts dropped) per employee id, from one query. Employees without
     * a personnel record, or with a blank one, are absent: the caller decides the fallback.
     */
    fun displayNamesByEmployeeIds(ids: Collection<UUID>): Map<UUID, String>
}
