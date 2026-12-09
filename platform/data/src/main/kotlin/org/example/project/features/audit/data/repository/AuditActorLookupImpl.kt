package org.example.project.features.audit.data.repository

import org.example.project.db.DatabaseEngine
import org.example.project.features.audit.domain.models.AuditActor
import org.example.project.features.audit.domain.repository.AuditActorLookup
import org.example.project.platform.db.PlatformDatabases
import java.util.UUID
import kotlin.uuid.ExperimentalUuidApi
import kotlin.uuid.Uuid
import kotlin.uuid.toJavaUuid
import kotlin.uuid.toKotlinUuid

/**
 * [AuditActorLookup] on any [DatabaseEngine]. Plain data access: never opens a transaction.
 *
 * [employeeByIdOrNumber] tries the id first when [idOrNumber] parses as a UUID, then the employee
 * number: the two lookups `Employee.find { id eq … or (employeeNumber eq …) }` combined, with the id
 * match deterministic when both would match.
 */
@OptIn(ExperimentalUuidApi::class)
class AuditActorLookupImpl(
    engine: DatabaseEngine,
) : AuditActorLookup {
    private val queries = PlatformDatabases.create(engine.driver).auditActorQueries

    override fun employeeByIdOrNumber(idOrNumber: String): AuditActor? {
        val byId = parseUuid(idOrNumber)?.let { id -> queries.employeeById(id, ::toActor).executeAsOneOrNull() }
        return byId ?: queries.employeeByNumber(idOrNumber, ::toActor).executeAsOneOrNull()
    }

    override fun terminalClientIdForDevice(deviceId: String): String? = queries.terminalClientIdForDevice(deviceId).executeAsOneOrNull()

    private fun parseUuid(text: String): Uuid? = runCatching { UUID.fromString(text).toKotlinUuid() }.getOrNull()

    /** `Employee.fullName`: the personnel record's "first last" when one exists, else the username. */
    private fun toActor(
        employeeId: Uuid,
        employeeNumber: String,
        username: String,
        firstName: String?,
        lastName: String?,
    ): AuditActor {
        val fullName = if (firstName != null && lastName != null) "$firstName $lastName" else username
        return AuditActor(id = employeeId.toJavaUuid(), employeeNumber = employeeNumber, fullName = fullName)
    }
}
