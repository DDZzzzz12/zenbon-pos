package org.example.project.features.audit.domain.models

import org.example.project.money.Decimal

/**
 * One row to append to `transaction_audit_log`: one field per column except the generated id. The text
 * columns keep their stored forms (`timestamp` and `createdAt` are the application's own strings).
 * [entityName] and [fiscalRecordId] are clipped to the column widths (255 and 100) on insert, never
 * rejected: an overflow must not lose the audit row.
 */
data class NewTransactionAudit(
    val transactionId: String,
    val employeeId: String,
    val employeeNumber: String,
    val authorizationType: String,
    val authorizingManagerId: String?,
    val authorizingManagerName: String?,
    val operation: String,
    val entityType: String,
    val entityId: String,
    val entityName: String?,
    val beforeState: String?,
    val afterState: String?,
    val changesSummary: String?,
    val deviceId: String?,
    val ipAddress: String?,
    val reason: String?,
    val amountImpact: Decimal?,
    val currencyCode: String,
    val metadata: String?,
    val timestamp: String,
    val fiscalRecordId: String?,
    val traceId: String?,
    val createdAt: String,
)
