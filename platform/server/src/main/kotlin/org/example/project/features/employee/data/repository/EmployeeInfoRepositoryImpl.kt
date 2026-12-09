package org.example.project.features.employee.data.repository

import kotlinx.datetime.LocalDate
import kotlinx.datetime.LocalDateTime
import org.example.project.core.domain.dto.employee.EmployeeInfoDto
import org.example.project.core.domain.enums.employee.ContractedHoursPeriod
import org.example.project.core.domain.enums.employee.EmploymentStatus
import org.example.project.db.DatabaseEngine
import org.example.project.features.employee.domain.models.EmployeeInfoRecord
import org.example.project.features.employee.domain.repository.EmployeeInfoRepository
import org.example.project.features.employee.mapper.toBigDecimalOrNull
import org.example.project.features.employee.mapper.toLocalDateOrNull
import org.example.project.money.Decimal
import org.example.project.platform.db.PlatformDatabases
import org.example.project.utils.formatter.currentTimeStamp
import java.util.UUID
import kotlin.uuid.ExperimentalUuidApi
import kotlin.uuid.Uuid
import kotlin.uuid.toJavaUuid
import kotlin.uuid.toKotlinUuid

/**
 * [EmployeeInfoRepository] on any [DatabaseEngine] (SQLite or PostgreSQL). Never opens
 * a transaction: the service owns the boundary.
 *
 * The 1:1 with the employee is stored on both sides, and both are written here: create inserts the record
 * (`employee_info.employee_id`) and points `employees.info_id` at it; delete clears `employees.info_id`
 * first. Production Postgres has an `ON DELETE SET NULL` FK on `info_id` (Flyway V84) that would do it, and so
 * does the SQLite schema, but the Postgres test schema from `:platform-pgcheck` carries none (it would form a
 * cycle with `employee_info.employee_id`), so the detach is explicit and works on every schema.
 */
@OptIn(ExperimentalUuidApi::class)
class EmployeeInfoRepositoryImpl(
    private val engine: DatabaseEngine,
) : EmployeeInfoRepository {
    private val queries = PlatformDatabases.create(engine.driver).employeeInfoQueries

    override fun createEmployeeInfo(request: EmployeeInfoDto.CreateEmployeeInfoRequestDto): EmployeeInfoRecord {
        request.validate()

        val employeeId = UUID.fromString(request.employeeId)
        val employee = employeeId.toKotlinUuid()
        if (queries.countEmployee(employee).executeAsOne() == 0L) {
            throw NoSuchElementException("Employee not found: ${request.employeeId}")
        }
        if (queries.countByEmployeeId(employee).executeAsOne() > 0L) {
            throw IllegalStateException("Employee info already exists for employee: ${request.employeeId}")
        }

        val timestamp = currentTimeStamp()
        queries.insert(
            employeeId = employee,
            firstName = request.firstName,
            lastName = request.lastName,
            email = request.email,
            phoneNumber = request.phoneNumber,
            dateOfBirth = request.dateOfBirth.toLocalDateOrNull(),
            street = request.street,
            city = request.city,
            state = request.state,
            zipCode = request.zipCode,
            // Raw, as the DAO wrote it: a null country is stored NULL, not the column's 'DE' default.
            country = request.country,
            hireDate = request.hireDate.toLocalDateOrNull(),
            jobTitle = request.jobTitle,
            hourlyRate = request.hourlyRate.toDecimalOrNull(),
            salary = request.salary.toDecimalOrNull(),
            contractedHours = request.contractedHours.toDecimalOrNull(),
            contractedHoursPeriod = request.contractedHoursPeriod?.name,
            createdAt = timestamp,
            updatedAt = timestamp,
        )
        val id = engine.sql.lastInsertId()
        // The traversal side (employees.info_id), which DSFinV-K's BEDIENER_NAME reads.
        queries.linkEmployee(infoId = id, employeeId = employee)
        return requireNotNull(getEmployeeInfoById(id.toInt())) { "EmployeeInfo $id vanished right after its insert" }
    }

    override fun getEmployeeInfoById(employeeInfoId: Int): EmployeeInfoRecord? = queries.selectById(employeeInfoId.toLong(), ::toRecord).executeAsOneOrNull()

    override fun getEmployeeInfoByEmployeeId(employeeId: UUID): EmployeeInfoRecord? =
        queries.selectByEmployeeId(employeeId.toKotlinUuid(), ::toRecord).executeAsOneOrNull()

    override fun updateEmployeeInfo(
        employeeInfoId: Int,
        updateData: EmployeeInfoDto.UpdateEmployeeInfoRequestDto,
    ): EmployeeInfoRecord? {
        updateData.validate()
        val current = getEmployeeInfoById(employeeInfoId) ?: return null
        return applyUpdate(current, updateData)
    }

    override fun updateEmployeeInfoByEmployeeId(
        employeeId: UUID,
        updateData: EmployeeInfoDto.UpdateEmployeeInfoRequestDto,
    ): EmployeeInfoRecord? {
        updateData.validate()
        val current = getEmployeeInfoByEmployeeId(employeeId) ?: return null
        return applyUpdate(current, updateData)
    }

    /**
     * The shared body of both updates: a field that is null in the request keeps its value; a blank
     * optional string clears it; a date or decimal that does not parse (blank included) clears it.
     * `updated_at` is always stamped.
     *
     * Only the columns whose resolved value differs from [current] are written; every other column keeps
     * what is stored at write time (the SQL reads it then), so an edit another writer committed after
     * [current] was read survives an editor that echoes the record back.
     */
    private fun applyUpdate(
        current: EmployeeInfoRecord,
        updateData: EmployeeInfoDto.UpdateEmployeeInfoRequestDto,
    ): EmployeeInfoRecord {
        val email = updateData.email.clearing(current.email)
        val phoneNumber = updateData.phoneNumber.clearing(current.phoneNumber)
        val dateOfBirth = updateData.dateOfBirth.parsed(current.dateOfBirth) { it.toLocalDateOrNull() }
        val street = updateData.street.clearing(current.street)
        val city = updateData.city.clearing(current.city)
        val state = updateData.state.clearing(current.state)
        val zipCode = updateData.zipCode.clearing(current.zipCode)
        val country = updateData.country.clearing(current.country)
        val hireDate = updateData.hireDate.parsed(current.hireDate) { it.toLocalDateOrNull() }
        val jobTitle = updateData.jobTitle.clearing(current.jobTitle)
        val hourlyRate = updateData.hourlyRate.parsed(current.hourlyRate) { it.toDecimalOrNull() }
        val salary = updateData.salary.parsed(current.salary) { it.toDecimalOrNull() }
        val contractedHours = updateData.contractedHours.parsed(current.contractedHours) { it.toDecimalOrNull() }
        queries.updateById(
            // Not clearable (validate() rejects a blank name): null keeps the stored value.
            firstName = updateData.firstName?.takeIf { it != current.firstName },
            lastName = updateData.lastName?.takeIf { it != current.lastName },
            setEmail = email != null,
            email = email?.value,
            setPhoneNumber = phoneNumber != null,
            phoneNumber = phoneNumber?.value,
            setDateOfBirth = dateOfBirth != null,
            dateOfBirth = dateOfBirth?.value,
            setStreet = street != null,
            street = street?.value,
            setCity = city != null,
            city = city?.value,
            setState = state != null,
            state = state?.value,
            setZipCode = zipCode != null,
            zipCode = zipCode?.value,
            setCountry = country != null,
            country = country?.value,
            setHireDate = hireDate != null,
            hireDate = hireDate?.value,
            setJobTitle = jobTitle != null,
            jobTitle = jobTitle?.value,
            setHourlyRate = hourlyRate != null,
            hourlyRate = hourlyRate?.value,
            setSalary = salary != null,
            salary = salary?.value,
            setContractedHours = contractedHours != null,
            contractedHours = contractedHours?.value,
            // Not clearable: the request has no "clear" marker for the enum.
            contractedHoursPeriod = updateData.contractedHoursPeriod?.takeIf { it != current.contractedHoursPeriod }?.name,
            updatedAt = currentTimeStamp(),
            id = current.id.toLong(),
        )
        return requireNotNull(getEmployeeInfoById(current.id)) { "EmployeeInfo ${current.id} vanished during its update" }
    }

    override fun deleteEmployeeInfo(employeeInfoId: Int) {
        val info =
            getEmployeeInfoById(employeeInfoId)
                ?: throw NoSuchElementException("EmployeeInfo not found: $employeeInfoId")
        detachAndDelete(info.id)
    }

    override fun deleteEmployeeInfoByEmployeeId(employeeId: UUID) {
        val info =
            getEmployeeInfoByEmployeeId(employeeId)
                ?: throw NoSuchElementException("EmployeeInfo not found for employee: $employeeId")
        detachAndDelete(info.id)
    }

    /**
     * Clears `employees.info_id`, then deletes the record. A delete that tears down only one side would leave
     * the back-reference dangling where no FK nulls it: production Postgres (V84) and SQLite have one, the
     * Postgres test schema does not.
     */
    private fun detachAndDelete(employeeInfoId: Int) {
        val id = employeeInfoId.toLong()
        queries.detachEmployees(infoId = id)
        queries.deleteById(id)
    }

    override fun getAllEmployeeInfo(
        limit: Int,
        offset: Int,
    ): List<EmployeeInfoRecord> = queries.selectPage(limit = limit.toLong(), offset = offset.toLong(), mapper = ::toRecord).executeAsList()

    override fun searchEmployeeInfoByName(
        searchTerm: String,
        limit: Int,
        offset: Int,
        includeInactive: Boolean,
    ): List<EmployeeInfoRecord> =
        queries
            .searchByName(
                term = searchTerm,
                employmentStatus = if (includeInactive) null else EmploymentStatus.ACTIVE.name,
                limit = limit.toLong(),
                offset = offset.toLong(),
                mapper = ::toRecord,
            ).executeAsList()

    override fun employeeInfoExists(employeeId: UUID): Boolean = queries.countByEmployeeId(employeeId.toKotlinUuid()).executeAsOne() > 0L

    override fun getEmployeeInfoCount(): Long = queries.countAll().executeAsOne()

    override fun displayNamesByEmployeeIds(ids: Collection<UUID>): Map<UUID, String> {
        if (ids.isEmpty()) return emptyMap()
        // Chunked so a large list stays below every engine's bind-parameter limit.
        return ids
            .distinct()
            .chunked(IN_LIST_CHUNK)
            .flatMap { chunk ->
                queries
                    .selectNamesByEmployeeIds(chunk.map { it.toKotlinUuid() }) { employeeId, firstName, lastName ->
                        employeeId.toJavaUuid() to joined(firstName, lastName)
                    }.executeAsList()
            }.toMap()
            .filterValues { it.isNotBlank() }
    }

    /** `EmployeeHrNames`' rule: the non-blank parts, joined by one space. */
    private fun joined(
        firstName: String,
        lastName: String,
    ): String = listOf(firstName, lastName).filter { it.isNotBlank() }.joinToString(" ")

    @Suppress("LongParameterList")
    private fun toRecord(
        id: Long,
        employeeId: Uuid,
        firstName: String,
        lastName: String,
        email: String?,
        phoneNumber: String?,
        dateOfBirth: LocalDate?,
        street: String?,
        city: String?,
        state: String?,
        zipCode: String?,
        country: String?,
        hireDate: LocalDate?,
        jobTitle: String?,
        hourlyRate: Decimal?,
        salary: Decimal?,
        contractedHours: Decimal?,
        contractedHoursPeriod: String?,
        createdAt: LocalDateTime,
        updatedAt: LocalDateTime,
    ) = EmployeeInfoRecord(
        id = id.toInt(),
        employeeId = employeeId.toJavaUuid(),
        firstName = firstName,
        lastName = lastName,
        email = email,
        phoneNumber = phoneNumber,
        dateOfBirth = dateOfBirth,
        street = street,
        city = city,
        state = state,
        zipCode = zipCode,
        country = country,
        hireDate = hireDate,
        jobTitle = jobTitle,
        hourlyRate = hourlyRate,
        salary = salary,
        contractedHours = contractedHours,
        // Strict, as the former Exposed enumerationByName column was: an unknown value is a broken row.
        contractedHoursPeriod = contractedHoursPeriod?.let { ContractedHoursPeriod.valueOf(it) },
        createdAt = createdAt,
        updatedAt = updatedAt,
    )

    private companion object {
        const val IN_LIST_CHUNK = 500
    }
}

/**
 * A clearable string column: a blank value is the "clear this field" marker and is stored as null, never as
 * `''`. Null (not sent) keeps the column, and so does a value equal to [current].
 */
private fun String?.clearing(current: String?): ColumnWrite<String?>? = this?.ifBlank { null }.changedFrom(this != null, current)

/**
 * A clearable parsed column: a sent value is written as its parse, which is null (a clear) for blank or junk.
 * Null (not sent) keeps the column, and so does a parse equal to [current].
 */
private inline fun <T> String?.parsed(
    current: T?,
    parse: (String) -> T?,
): ColumnWrite<T?>? = this?.let(parse).changedFrom(this != null, current)

/**
 * The money/hours parse the former Exposed repository used (`toBigDecimalOrNull`: blank or junk → null, exponent
 * notation accepted), carried into [Decimal] through its plain string.
 */
private fun String?.toDecimalOrNull(): Decimal? = toBigDecimalOrNull()?.let { Decimal.parse(it.toPlainString()) }
