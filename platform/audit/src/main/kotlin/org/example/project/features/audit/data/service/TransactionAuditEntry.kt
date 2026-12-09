package org.example.project.features.audit.data.service

/**
 * The content of one `transaction_audit_log` row, as `TransactionAuditService.logTransaction` takes it: its
 * parameters as one value, so a caller that must write the row inside its own transaction can build it with
 * [TransactionAuditRows.build] and append it through `AuditWriteRepository.insertTransactionAudit`.
 */
data class TransactionAuditEntry(
    val employeeId: String,
    val employeeName: String? = null,
    val employeeNumber: String,
    val authorizationType: String,
    val authorizingManagerId: String,
    val operation: String,
    val entityType: String,
    val entityId: String,
    val entityName: String? = null,
    val beforeState: Any? = null,
    val afterState: Any? = null,
    val deviceId: String? = null,
    val ipAddress: String? = null,
    val reason: String? = null,
    val fiscalRecordId: String? = null,
    val metadata: Map<String, Any>? = null,
    val traceId: String? = null,
)
