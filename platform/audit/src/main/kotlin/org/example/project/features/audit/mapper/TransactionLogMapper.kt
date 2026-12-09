package org.example.project.features.audit.mapper

import org.example.project.core.domain.dto.audit.TransactionAuditDto
import org.example.project.features.audit.domain.models.TransactionAuditRecord

/**
 * Map a stored transaction audit row to its DTO. The amount goes out as the plain decimal string (DTO
 * money is a string, never a number).
 */
fun TransactionAuditRecord.toDto(): TransactionAuditDto.TransactionAuditLogDto =
    TransactionAuditDto.TransactionAuditLogDto(
        id = this.id,
        transactionId = this.transactionId,
        employeeId = this.employeeId,
        employeeNumber = this.employeeNumber,
        authorizationType = this.authorizationType,
        authorizingManagerId = this.authorizingManagerId,
        authorizingManagerName = this.authorizingManagerName,
        operation = this.operation,
        entityType = this.entityType,
        entityId = this.entityId,
        entityName = this.entityName,
        beforeState = this.beforeState,
        afterState = this.afterState,
        changesSummary = this.changesSummary,
        deviceId = this.deviceId,
        ipAddress = this.ipAddress,
        reason = this.reason,
        amountImpact = this.amountImpact?.toPlainString(),
        currencyCode = this.currencyCode,
        metadata = this.metadata,
        timestamp = this.timestamp,
        fiscalRecordId = this.fiscalRecordId,
        traceId = this.traceId,
    )
