/**
 * Mapper functions for EmployeeInfo record conversions.
 *
 * Provides mapping between EmployeeInfo records and DTOs for API communication.
 * Handles data transformation, validation, and type conversions.
 *
 * @since 1.0.0
 * @author Generated with Claude Code
 */
package org.example.project.features.employee.mapper

import kotlinx.datetime.LocalDate
import org.example.project.core.domain.dto.employee.EmployeeInfoDto
import org.example.project.features.employee.domain.models.EmployeeInfoRecord
import java.math.BigDecimal

/**
 * Converts an EmployeeInfo record to response DTO.
 *
 * The decimals are rendered plain at the column scale (2): `12.50`, as `BigDecimal.toString()` rendered
 * the column's value.
 *
 * @return EmployeeInfoResponseDto with all employee information
 */
fun EmployeeInfoRecord.toResponseDto(): EmployeeInfoDto.EmployeeInfoResponseDto =
    EmployeeInfoDto.EmployeeInfoResponseDto(
        id = id,
        employeeId = employeeId.toString(),
        firstName = firstName,
        lastName = lastName,
        fullName = fullName,
        email = email,
        phoneNumber = phoneNumber,
        street = street,
        city = city,
        state = state,
        zipCode = zipCode,
        country = country,
        dateOfBirth = dateOfBirth?.toString(),
        hireDate = hireDate?.toString(),
        jobTitle = jobTitle,
        hourlyRate = hourlyRate?.toPlainString(),
        salary = salary?.toPlainString(),
        contractedHours = contractedHours?.toPlainString(),
        contractedHoursPeriod = contractedHoursPeriod,
        createdAt = createdAt.toString(),
        updatedAt = updatedAt.toString(),
    )

/**
 * Converts an EmployeeInfo record to summary DTO.
 *
 * @return EmployeeInfoSummaryDto with essential information
 */
fun EmployeeInfoRecord.toSummaryDto(): EmployeeInfoDto.EmployeeInfoSummaryDto =
    EmployeeInfoDto.EmployeeInfoSummaryDto(
        id = id,
        employeeId = employeeId.toString(),
        fullName = fullName,
        email = email,
        jobTitle = jobTitle,
        hireDate = hireDate?.toString(),
    )

/**
 * Helper function to safely parse LocalDate from string.
 *
 * @param dateString The date string to parse (YYYY-MM-DD format)
 * @return LocalDate object or null if parsing fails
 */
fun String?.toLocalDateOrNull(): LocalDate? =
    try {
        if (this.isNullOrBlank()) null else LocalDate.parse(this)
    } catch (e: Exception) {
        null
    }

/**
 * Helper function to safely parse BigDecimal from string.
 *
 * @param numberString The number string to parse
 * @return BigDecimal object or null if parsing fails
 */
fun String?.toBigDecimalOrNull(): BigDecimal? =
    try {
        if (this.isNullOrBlank()) null else BigDecimal(this)
    } catch (e: Exception) {
        null
    }
