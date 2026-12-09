package org.example.project.features.employee.data.repository

import org.example.project.core.domain.enums.auth.Capability
import org.example.project.core.domain.enums.employee.EmploymentStatus
import org.example.project.db.DatabaseEngine
import org.example.project.features.employee.domain.repository.PermissionGroupRepository
import org.example.project.platform.db.PlatformDatabases
import org.example.project.utils.formatter.currentTimeStamp
import org.slf4j.LoggerFactory
import java.util.UUID
import kotlin.uuid.ExperimentalUuidApi
import kotlin.uuid.toJavaUuid
import kotlin.uuid.toKotlinUuid

/**
 * [PermissionGroupRepository] on any [DatabaseEngine] (SQLite or PostgreSQL). Never opens a transaction:
 * the service owns the boundary, so a guardrail rejection rolls the whole edit back rather than leaving a
 * group half-changed.
 */
@OptIn(ExperimentalUuidApi::class)
class PermissionGroupRepositoryImpl(
    private val engine: DatabaseEngine,
) : PermissionGroupRepository {
    private val logger = LoggerFactory.getLogger(PermissionGroupRepositoryImpl::class.java)
    private val queries = PlatformDatabases.create(engine.driver).permissionGroupQueries

    override fun listGroups(): List<PermissionGroupRepository.GroupRecord> {
        // Two reads, not one per group: every capability row is fetched once and attached in memory.
        val capabilitiesByGroup =
            queries
                .selectAllCapabilities()
                .executeAsList()
                .groupBy({ it.group_id }, { it.capability })
        return queries
            .selectAllGroups { id, code, name, description, isSystem, isDeletable, memberCount ->
                PermissionGroupRepository.GroupRecord(
                    code = code,
                    name = name,
                    description = description,
                    isSystem = isSystem,
                    isDeletable = isDeletable,
                    capabilities = parseCapabilities(capabilitiesByGroup[id].orEmpty()),
                    memberCount = memberCount.toInt(),
                )
            }.executeAsList()
    }

    override fun findGroup(code: String): PermissionGroupRepository.GroupRecord? =
        queries
            .selectGroupByCode(code) { id, groupCode, name, description, isSystem, isDeletable, memberCount ->
                PermissionGroupRepository.GroupRecord(
                    code = groupCode,
                    name = name,
                    description = description,
                    isSystem = isSystem,
                    isDeletable = isDeletable,
                    capabilities = capabilitiesOf(id),
                    memberCount = memberCount.toInt(),
                )
            }.executeAsOneOrNull()

    override fun createGroup(
        code: String,
        name: String,
        description: String?,
        capabilities: Set<Capability>,
    ): Boolean {
        // Checked first; the unique index on code backstops a concurrent create.
        if (idOf(code) != null) return false
        // Operator-created, so never a system group: its capability set stays editable and it can be
        // deleted once nobody points at it.
        val id = insertGroup(code, name, description, isSystem = false)
        capabilities.forEach { queries.insertCapability(groupId = id, capability = it.name) }
        return true
    }

    override fun updateGroupMetadata(
        code: String,
        name: String?,
        description: String?,
    ): Boolean {
        val id = idOf(code) ?: return false
        queries.updateMetadata(name = name, description = description, updatedAt = currentTimeStamp(), id = id)
        return true
    }

    override fun replaceCapabilities(
        code: String,
        capabilities: Set<Capability>,
    ): Boolean {
        val id = idOf(code) ?: return false
        // Remove first, then insert, so a capability moved between groups is never momentarily held by both.
        queries.deleteCapabilitiesOfGroup(id)
        capabilities.forEach { queries.insertCapability(groupId = id, capability = it.name) }
        queries.touchUpdatedAt(updatedAt = currentTimeStamp(), id = id)
        return true
    }

    override fun deleteGroup(code: String): Boolean {
        val id = idOf(code) ?: return false
        queries.deleteCapabilitiesOfGroup(id)
        // A group with members is refused by the employee_permission_group foreign key (ON DELETE RESTRICT).
        queries.deleteGroup(id)
        return true
    }

    override fun memberCount(code: String): Int {
        val id = idOf(code) ?: return 0
        return queries.countMembers(id).executeAsOne().toInt()
    }

    override fun groupCodesOf(employeeIds: Collection<UUID>): Map<UUID, String> {
        if (employeeIds.isEmpty()) return emptyMap()
        // Chunked so a large staff list stays below every engine's bind-parameter limit.
        return employeeIds
            .distinct()
            .chunked(IN_LIST_CHUNK)
            .flatMap { chunk ->
                queries
                    .selectGroupCodesOfEmployees(chunk.map { it.toKotlinUuid() }) { employeeId, code -> employeeId.toJavaUuid() to code }
                    .executeAsList()
            }.toMap()
    }

    override fun activeHolderCount(capability: Capability): Int =
        // Employment status matters: a deactivated admin cannot log in to undo a lockout, so counting
        // them would make the guardrail pass on a shop that has in fact locked itself out.
        queries
            .countHoldersWithStatus(employmentStatus = EmploymentStatus.ACTIVE.name, capability = capability.name)
            .executeAsOne()
            .toInt()

    override fun assignmentOf(employeeId: UUID): PermissionGroupRepository.GroupAssignment? =
        queries
            .selectAssignmentOf(employeeId.toKotlinUuid()) { id, code ->
                PermissionGroupRepository.GroupAssignment(groupCode = code, capabilities = capabilitiesOf(id))
            }.executeAsOneOrNull()

    override fun capabilitiesOfCode(code: String): Set<Capability>? = idOf(code)?.let(::capabilitiesOf)

    override fun reconcileSystemGroup(
        code: String,
        name: String,
        description: String?,
        capabilities: Set<Capability>,
    ) {
        val existing = findGroupRow(code)
        val id = existing?.id ?: insertGroup(code, name, description, isSystem = true)

        // Display metadata follows the definition, so a renamed group does not keep its old label forever
        // on an upgraded database. Untouched (updated_at included) when nothing drifted.
        if (existing != null && (existing.name != name || existing.description != description)) {
            queries.setNameAndDescription(name = name, description = description, updatedAt = currentTimeStamp(), id = id)
        }

        // Raw strings on purpose: a value this build does not know is not wanted, so it is removed too.
        val want = capabilities.map { it.name }.toSet()
        val have = queries.selectCapabilitiesOfGroup(id).executeAsList().toSet()
        // Remove first, so a capability that moved between groups cannot be briefly held by both. The set
        // difference is computed up front, so no insert can collide with an existing row.
        (have - want).forEach { stale -> queries.deleteCapability(groupId = id, capability = stale) }
        (want - have).forEach { missing -> queries.insertCapability(groupId = id, capability = missing) }
    }

    private fun insertGroup(
        code: String,
        name: String,
        description: String?,
        isSystem: Boolean,
    ): Long {
        val now = currentTimeStamp()
        queries.insertGroup(
            code = code,
            name = name,
            description = description,
            isSystem = isSystem,
            isDeletable = !isSystem,
            createdAt = now,
            updatedAt = now,
        )
        return engine.sql.lastInsertId()
    }

    private fun idOf(code: String): Long? = queries.selectGroupIdByCode(code).executeAsOneOrNull()

    private fun findGroupRow(code: String) = queries.selectGroupByCode(code).executeAsOneOrNull()

    private fun capabilitiesOf(groupId: Long): Set<Capability> = parseCapabilities(queries.selectCapabilitiesOfGroup(groupId).executeAsList())

    private fun parseCapabilities(names: Collection<String>): Set<Capability> =
        names
            .mapNotNull { name ->
                Capability.entries.firstOrNull { it.name == name }
                    ?: null.also {
                        // No FK to the enum by design, so an unknown value means the database is ahead of
                        // this build. Report the group without it rather than failing.
                        logger.error("Unknown capability '{}' in permission_group_capability", name)
                    }
            }.toSet()

    private companion object {
        const val IN_LIST_CHUNK = 500
    }
}
