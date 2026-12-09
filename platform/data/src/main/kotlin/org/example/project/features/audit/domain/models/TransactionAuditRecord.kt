package org.example.project.features.audit.domain.models

import org.example.project.money.Decimal

/**
 * One stored `transaction_audit_log` row: one field per column. [timestamp] and [createdAt] are the
 * application's own strings, kept as stored.
 */
data class TransactionAuditRecord(
    val id: Long,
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
