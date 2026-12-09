package org.example.project.utils.errorHandling

import org.example.project.utils.log.AuditEntityRef

/**
 * What an audited operation is and how its audit row names it: the parameters of
 * [ExceptionConverter.catchingThrows] minus `undoBlock` and `block`, for
 * [OperationAuditor.audited] and [OperationAuditor.mutate].
 *
 * @property context Free-text call description for the logs and the rows' metadata; for a failed
 *   [OperationAuditor.mutate] its first non-employee `name=value` pair is the `ERROR` entry-log row's id
 * @property employeeId The acting employee, by id or employee number
 * @property operation The operation name; only operations in [OperationAuditor]'s whitelist write an
 *   audit row (an entry-log row is written regardless)
 * @property entityType The audit row's `entity_type`
 * @property deviceId The device the request came from; the row stores the paired terminal's TSE client id
 * @property auditEntity Names the entity the success row is about; null degrades the row to `UNKNOWN`
 *   quietly, a throw degrades it with a warning (see [AuditEntityRef])
 * @property failedEntityId The entity id a failure row records, when it is known before the block runs
 * @property auditState Renders the success row's `after_state` as JSON; without it, `toString()`
 */
data class AuditSpec<T>(
    val context: String? = null,
    val employeeId: String? = null,
    val operation: String? = null,
    val entityType: String? = null,
    val deviceId: String? = null,
    val auditEntity: ((T) -> AuditEntityRef?)? = null,
    val failedEntityId: String? = null,
    val auditState: ((T) -> String)? = null,
)
