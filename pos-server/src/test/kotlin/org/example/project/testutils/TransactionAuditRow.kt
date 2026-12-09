package org.example.project.testutils

import java.math.BigDecimal

/** One stored audit row, one field per column. */
data class TransactionAuditRow(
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
    val amountImpact: BigDecimal?,
    val currencyCode: String,
    val metadata: String?,
    val timestamp: String,
    val fiscalRecordId: String?,
    val traceId: String?,
    val createdAt: String,
)
