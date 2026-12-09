package org.example.project.features.employee.data.repository

import kotlinx.datetime.LocalDateTime
import org.example.project.core.domain.dto.employee.EmployeeDto
import org.example.project.core.domain.enums.employee.EmployeeRole
import org.example.project.core.domain.enums.employee.EmploymentStatus
import org.example.project.db.DatabaseEngine
import org.example.project.features.employee.domain.models.EmployeeRecord
import org.example.project.features.employee.domain.repository.EmployeeRepository
import org.example.project.features.terminal.domain.TerminalEmployee
import org.example.project.platform.db.PlatformDatabases
import org.example.project.utils.formatter.currentTimeStamp
import java.util.UUID
import kotlin.uuid.ExperimentalUuidApi
import kotlin.uuid.Uuid
import kotlin.uuid.toJavaUuid
import kotlin.uuid.toKotlinUuid

/**
 * [EmployeeRepository] on any [DatabaseEngine] (SQLite or PostgreSQL). Never opens a transaction: the
 * service owns the boundary.
 *
 * The stored role is read leniently ([EmployeeRole.getRole]) and written as the enum name; every SQL
 * comparison on it binds the exact string, so a legacy spelling is never silently matched or excluded.
 */
@OptIn(ExperimentalUuidApi::class)
class EmployeeRepositoryImpl(
    engine: DatabaseEngine,
) : EmployeeRepository {
    private val queries = PlatformDatabases.create(engine.driver).employeeQueries

    override fun createEmployee(
        employeeRequest: EmployeeDto.CreateEmployeeRequestDto,
        employeeNumber: String,
    ): EmployeeRecord {
        // Resolved before the insert, so an unknown status fails with nothing written.
        val role = EmployeeRole.getRole(employeeRequest.role)
        val status = EmploymentStatus.valueOf(employeeRequest.employmentStatus)
        val timestamp = currentTimeStamp()
        val id = UUID.randomUUID()
        queries.insert(
            id = id.toKotlinUuid(),
            username = employeeRequest.username,
            // Already hashed by the service.
            passwordHash = employeeRequest.password,
            employeeNumber = employeeNumber,
            employmentStatus = status.name,
            role = role.name,
            pin = employeeRequest.pin,
            createdAt = timestamp,
            updatedAt = timestamp,
            notes = employeeRequest.notes,
            languagePreference = employeeRequest.languagePreference.uppercase(),
            trainingMode = employeeRequest.trainingMode,
            personnelNumber = employeeRequest.personnelNumber?.trim()?.ifBlank { null },
        )
        assignPermissionGroup(id, role)
        return requireNotNull(getEmployeeById(id)) { "Employee $id vanished right after its insert" }
    }

    override fun getEmployeeById(employeeId: UUID): EmployeeRecord? = queries.selectById(employeeId.toKotlinUuid(), ::toRecord).executeAsOneOrNull()

    override fun getEmployeeByUsername(username: String): EmployeeRecord? = queries.selectByUsername(username, ::toRecord).executeAsOneOrNull()

    override fun getEmployeeByEmployeeNumber(employeeNumber: String): EmployeeRecord? =
        queries.selectByEmployeeNumber(employeeNumber, ::toRecord).executeAsOneOrNull()

    /**
     * Only numbers shaped `<prefix><digits>` (or the legacy `<prefix>-<digits>`) count, and the
     * maximum is numeric, not textual: `TERMINAL-DEVICE` also starts with `T` and sorts above `T001`,
     * and `K9` sorts above `K100`. Taking the text maximum offered `T001` forever.
     */
    override fun getNextEmployeeNumber(prefix: String): String {
        val highest =
            queries
                .selectNumbersWithPrefix(prefix)
                .executeAsList()
                .mapNotNull { sequenceNumberOf(it, prefix) }
                .maxOrNull() ?: 0
        return "$prefix${(highest + 1).toString().padStart(3, '0')}"
    }

    private fun sequenceNumberOf(
        employeeNumber: String,
        prefix: String,
    ): Int? {
        val digits = employeeNumber.removePrefix(prefix).removePrefix("-")
        if (digits.isEmpty() || !digits.all { it in '0'..'9' }) return null
        return digits.toIntOrNull()
    }

    /**
     * The roster read: everyone who works here, paged, in employee-number order.
     *
     * The shared login-less `terminal-device` account is excluded **in the query**: it is a device
     * principal, not a person, and removing it from a page afterwards would return a short page and make
     * the caller believe the roster had ended. `active = false` means INACTIVE only, never TERMINATED or
     * ON_LEAVE.
     */
    override fun getAllEmployees(
        limit: Int,
        offset: Int,
        active: Boolean?,
    ): List<EmployeeRecord> {
        val status = active?.let { if (it) EmploymentStatus.ACTIVE else EmploymentStatus.INACTIVE }
        return queries
            .selectPage(
                deviceUsername = TerminalEmployee.USERNAME,
                employmentStatus = status?.name,
                limit = limit.toLong(),
                offset = offset.toLong(),
                mapper = ::toRecord,
            ).executeAsList()
    }

    /**
     * Writes only the columns [updateData] changes relative to the row as read here, as the DAO did: an
     * unchanged column is passed as "keep" (NULL for a COALESCE column, a false set flag for a clearable
     * one), so the UPDATE leaves whatever is stored at write time. A concurrent writer's change to a
     * column this request does not change therefore survives, even when an editor echoes the whole record.
     */
    override fun updateEmployee(
        employeeId: UUID,
        updateData: EmployeeDto.UpdateEmployeeRequestDto,
    ): EmployeeRecord? {
        val current = getEmployeeById(employeeId) ?: return null
        val newRole = updateData.role?.let { EmployeeRole.getRole(it) } ?: current.role
        val roleChanged = newRole != current.role
        val notes = updateData.notes?.let { it.ifBlank { null } }.changedFrom(updateData.notes != null, current.notes)
        val personnelNumber =
            updateData.personnelNumber
                ?.trim()
                ?.ifBlank { null }
                .changedFrom(updateData.personnelNumber != null, current.personnelNumber)
        val costCenter =
            resolveCostCenter(updateData.defaultCostCenterId, current.defaultCostCenterId)
                .changedFrom(updateData.defaultCostCenterId != null, current.defaultCostCenterId)
        queries.updateEditable(
            // Null keeps the stored string: an unchanged role is not rewritten (a legacy spelling stays).
            role = newRole.name.takeIf { roleChanged },
            pin = updateData.pin?.takeIf { it != current.pin },
            // Not uppercased, unlike create.
            languagePreference = updateData.languagePreference?.takeIf { it != current.languagePreference },
            employmentStatus =
                updateData.employmentStatus
                    ?.let { EmploymentStatus.valueOf(it) }
                    ?.takeIf { it != current.employmentStatus }
                    ?.name,
            trainingMode = updateData.trainingMode?.takeIf { it != current.trainingMode },
            setNotes = notes != null,
            notes = notes?.value,
            setPersonnelNumber = personnelNumber != null,
            personnelNumber = personnelNumber?.value,
            setDefaultCostCenterId = costCenter != null,
            defaultCostCenterId = costCenter?.value?.toKotlinUuid(),
            updatedAt = currentTimeStamp(),
            id = employeeId.toKotlinUuid(),
        )

        // Follow a role CHANGE only. Re-deriving on every edit silently overwrote an explicit group
        // assignment (an accountant, an auditor) with the role's group; the "has none" clause still heals
        // an employee who somehow has no group (they would otherwise resolve to no capabilities).
        if (roleChanged || hasNoPermissionGroup(employeeId)) {
            assignPermissionGroup(employeeId, newRole)
        }
        return getEmployeeById(employeeId)
    }

    override fun deleteEmployee(
        employeeId: UUID,
        userId: String,
    ) {
        val employee = getEmployeeById(employeeId) ?: throw NoSuchElementException("Employee not found: $employeeId")
        if (employee.role == EmployeeRole.ADMIN) {
            throw IllegalArgumentException("Cannot delete admin employee")
        }
        queries.setEmploymentStatus(
            employmentStatus = EmploymentStatus.INACTIVE.name,
            updatedAt = currentTimeStamp(),
            id = employeeId.toKotlinUuid(),
        )
    }

    override fun updateLastLogin(
        employeeId: UUID,
        loginTime: LocalDateTime,
    ) {
        val updated = queries.setLastLogin(lastLogin = loginTime, updatedAt = currentTimeStamp(), id = employeeId.toKotlinUuid()).value
        if (updated == 0L) throw NoSuchElementException("Employee not found: $employeeId")
    }

    override fun setRotationPool(
        id: UUID,
        enabled: Boolean,
    ): EmployeeRecord? {
        if (queries.setRotationPool(enabled = enabled, id = id.toKotlinUuid()).value == 0L) return null
        return getEmployeeById(id)
    }

    /**
     * Active employees flagged for round-robin, in employee-number order. A stored `TERMINAL_DEVICE` row
     * (the order station's shared account) is never dealt a table, whatever its flag says.
     */
    override fun getActiveRotationPool(): List<EmployeeRecord> = queries.selectActiveRotationPool(::toRecord).executeAsList()

    /**
     * Point an employee at the permission group with this code. Idempotent: the primary key is the
     * employee alone, so an existing assignment is replaced. False, with nothing changed, if no group
     * carries the code.
     */
    override fun setPermissionGroupByCode(
        id: UUID,
        groupCode: String,
    ): Boolean {
        val groupId = queries.selectGroupIdByCode(groupCode).executeAsOneOrNull() ?: return false
        replaceGroupAssignment(id, groupId)
        return true
    }

    override fun findPermissionGroup(code: String): Pair<String, String>? =
        queries.selectGroupByCode(code) { groupCode, name -> groupCode to name }.executeAsOneOrNull()

    override fun getPermissionGroupCode(id: UUID): String? = queries.selectGroupCodeOf(id.toKotlinUuid()).executeAsOneOrNull()

    override fun updatePasswordHash(
        id: UUID,
        passwordHash: String,
    ): Boolean = queries.setPasswordHash(passwordHash = passwordHash, id = id.toKotlinUuid()).value > 0L

    override fun countActiveAdmins(): Long = queries.countActiveAdmins().executeAsOne()

    override fun countByRole(role: EmployeeRole): Long = queries.countByStoredRole(role.name).executeAsOne()

    override fun employeeNumbersByIds(ids: Collection<UUID>): Map<UUID, String> {
        if (ids.isEmpty()) return emptyMap()
        // Chunked so a large list stays below every engine's bind-parameter limit.
        return ids
            .distinct()
            .chunked(IN_LIST_CHUNK)
            .flatMap { chunk ->
                queries
                    .selectNumbersByIds(chunk.map { it.toKotlinUuid() }) { id, number -> id.toJavaUuid() to number }
                    .executeAsList()
            }.toMap()
    }

    override fun findOldestByStoredRole(storedRole: String): EmployeeRecord? = queries.selectOldestByStoredRole(storedRole, ::toRecord).executeAsOneOrNull()

    override fun renameAccount(
        id: UUID,
        username: String,
        employeeNumber: String,
    ) {
        queries.renameAccount(username = username, employeeNumber = employeeNumber, updatedAt = currentTimeStamp(), id = id.toKotlinUuid())
    }

    override fun insertDeviceAccount(
        username: String,
        employeeNumber: String,
    ): UUID {
        val id = UUID.randomUUID()
        val now = currentTimeStamp()
        queries.insertDeviceAccount(id = id.toKotlinUuid(), username = username, employeeNumber = employeeNumber, createdAt = now, updatedAt = now)
        return id
    }

    override fun deleteAll(): Int = queries.deleteAll().value.toInt()

    /** Blank clears the cost centre, a value replaces it (a malformed one throws), null keeps [current]. */
    private fun resolveCostCenter(
        requested: String?,
        current: UUID?,
    ): UUID? =
        when {
            requested == null -> current
            requested.isBlank() -> null
            else -> UUID.fromString(requested)
        }

    private fun hasNoPermissionGroup(employeeId: UUID): Boolean = queries.countGroupAssignments(employeeId.toKotlinUuid()).executeAsOne() == 0L

    /**
     * Put the employee in the permission group matching their role. The GROUP is the capability
     * authority; `role` survives for the JWT claim and client display. An employee with no assignment
     * resolves to NO capabilities, which is why a missing group fails loudly here.
     */
    private fun assignPermissionGroup(
        employeeId: UUID,
        role: EmployeeRole,
    ) {
        val groupId =
            queries.selectGroupIdByCode(role.name).executeAsOneOrNull()
                ?: throw IllegalStateException(
                    "No permission_group with code '${role.name}'. Seeding did not run — every " +
                        "employee in this group would silently hold no capabilities.",
                )
        replaceGroupAssignment(employeeId, groupId)
    }

    private fun replaceGroupAssignment(
        employeeId: UUID,
        groupId: Long,
    ) {
        val employee = employeeId.toKotlinUuid()
        queries.deleteGroupAssignment(employee)
        queries.insertGroupAssignment(employeeId = employee, groupId = groupId)
    }

    @Suppress("LongParameterList")
    private fun toRecord(
        id: Uuid,
        username: String,
        passwordHash: String,
        employeeNumber: String,
        employmentStatus: String,
        infoId: Long?,
        role: String,
        pin: String?,
        createdAt: LocalDateTime,
        updatedAt: LocalDateTime,
        lastLogin: LocalDateTime?,
        notes: String?,
        languagePreference: String,
        trainingMode: Boolean,
        defaultCostCenterId: Uuid?,
        personnelNumber: String?,
        inRotationPool: Boolean,
        infoFirstName: String?,
        infoLastName: String?,
    ) = EmployeeRecord(
        id = id.toJavaUuid(),
        username = username,
        passwordHash = passwordHash,
        employeeNumber = employeeNumber,
        // Strict, as the former Exposed column was: an unknown status is a broken row, not a default.
        employmentStatus = EmploymentStatus.valueOf(employmentStatus),
        infoId = infoId?.toInt(),
        role = EmployeeRole.getRole(role),
        pin = pin,
        createdAt = createdAt,
        updatedAt = updatedAt,
        lastLogin = lastLogin,
        notes = notes,
        languagePreference = languagePreference,
        trainingMode = trainingMode,
        defaultCostCenterId = defaultCostCenterId?.toJavaUuid(),
        personnelNumber = personnelNumber,
        inRotationPool = inRotationPool,
        infoFirstName = infoFirstName,
        infoLastName = infoLastName,
    )

    private companion object {
        const val IN_LIST_CHUNK = 500
    }
}
