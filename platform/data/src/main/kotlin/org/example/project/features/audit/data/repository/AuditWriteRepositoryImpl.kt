package org.example.project.features.audit.data.repository

import org.example.project.db.DatabaseEngine
import org.example.project.features.audit.domain.models.NewEntryLog
import org.example.project.features.audit.domain.models.NewTransactionAudit
import org.example.project.features.audit.domain.repository.AuditWriteRepository
import org.example.project.platform.db.PlatformDatabases
import org.example.project.utils.formatter.currentTimeStamp
import kotlin.uuid.ExperimentalUuidApi
import kotlin.uuid.toKotlinUuid

/**
 * [AuditWriteRepository] on any [DatabaseEngine] (SQLite or PostgreSQL). Plain data
 * access: never opens a transaction. The generated id is read back with [org.example.project.db.EngineSql.lastInsertId]
 * right after the insert, in the caller's transaction.
 *
 * `entry_log.created_at` is stamped here per insert from the shop clock ([currentTimeStamp]), exactly as
 * `EntryLogTable.createdAt`'s `clientDefault` did; the database's server time zone never applies.
 */
class AuditWriteRepositoryImpl(
    private val engine: DatabaseEngine,
) : AuditWriteRepository {
    private val queries = PlatformDatabases.create(engine.driver).auditWriteQueries

    @OptIn(ExperimentalUuidApi::class)
    override fun insertEntryLog(row: NewEntryLog): Long {
        queries.insertEntryLog(
            type = row.type.name,
            operation = row.operation.name,
            entityId = row.entityId,
            entityName = row.entityName.take(ENTRY_NAME_LENGTH),
            message = row.message?.take(ENTRY_MESSAGE_LENGTH),
            employeeId = row.employeeId?.toKotlinUuid(),
            createdAt = currentTimeStamp(),
        )
        return engine.sql.lastInsertId()
    }

    override fun insertTransactionAudit(row: NewTransactionAudit): Long {
        queries.insertTransactionAudit(
            transactionId = row.transactionId,
            employeeId = row.employeeId,
            employeeNumber = row.employeeNumber,
            authorizationType = row.authorizationType,
            authorizingManagerId = row.authorizingManagerId,
            authorizingManagerName = row.authorizingManagerName,
            operation = row.operation,
            entityType = row.entityType,
            entityId = row.entityId,
            entityName = row.entityName?.take(AUDIT_ENTITY_NAME_LENGTH),
            beforeState = row.beforeState,
            afterState = row.afterState,
            changesSummary = row.changesSummary,
            deviceId = row.deviceId,
            ipAddress = row.ipAddress,
            reason = row.reason,
            amountImpact = row.amountImpact,
            currencyCode = row.currencyCode,
            metadata = row.metadata,
            timestamp = row.timestamp,
            fiscalRecordId = row.fiscalRecordId?.take(FISCAL_RECORD_ID_LENGTH),
            traceId = row.traceId,
            createdAt = row.createdAt,
        )
        return engine.sql.lastInsertId()
    }

    private companion object {
        /** `entry_log.entity_name` is VARCHAR(50). */
        const val ENTRY_NAME_LENGTH = 50

        /** `entry_log.message` is VARCHAR(500). */
        const val ENTRY_MESSAGE_LENGTH = 500

        /** `transaction_audit_log.entity_name` is VARCHAR(255). */
        const val AUDIT_ENTITY_NAME_LENGTH = 255

        /** `transaction_audit_log.fiscal_record_id` is VARCHAR(100). */
        const val FISCAL_RECORD_ID_LENGTH = 100
    }
}
