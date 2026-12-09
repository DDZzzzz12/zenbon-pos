package org.example.project.features.audit.data.repository

import org.example.project.core.domain.dto.audit.TransactionAuditDto
import org.example.project.db.DatabaseEngine
import org.example.project.features.audit.domain.models.TransactionAuditRecord
import org.example.project.features.audit.domain.repository.TransactionAuditRepository
import org.example.project.money.Decimal
import org.example.project.platform.db.PlatformDatabases

/**
 * [TransactionAuditRepository] on any [DatabaseEngine] (SQLite or PostgreSQL). Plain
 * data access: never opens a transaction. Rows are written by `AuditWriteRepository`.
 *
 * Optional filters are bound as nullable parameters (null means "no filter"); [findPaginated] counts with
 * the same WHERE as the page. A blank `authorizationType` and a non-numeric amount bound are dropped here.
 */
class TransactionAuditRepositoryImpl(
    engine: DatabaseEngine,
) : TransactionAuditRepository {
    private val queries = PlatformDatabases.create(engine.driver).transactionAuditQueries

    override fun findByTransactionId(transactionId: String): TransactionAuditRecord? = queries.byTransactionId(transactionId, ::toRecord).executeAsOneOrNull()

    override fun findByQuery(query: TransactionAuditDto.TransactionAuditQueryDto): List<TransactionAuditRecord> =
        queries
            .byQuery(
                query.employeeId,
                query.authorizingManagerId,
                query.operation,
                query.entityType,
                query.entityId,
                query.fromDate,
                query.toDate,
                query.limit.toLong(),
                ::toRecord,
            ).executeAsList()

    override fun findByEmployee(
        employeeId: String,
        limit: Int,
    ): List<TransactionAuditRecord> = queries.byEmployee(employeeId, limit.toLong(), ::toRecord).executeAsList()

    override fun findByEntity(
        entityType: String,
        entityId: String,
    ): List<TransactionAuditRecord> = queries.byEntity(entityType, entityId, ::toRecord).executeAsList()

    override fun findPaginated(query: TransactionAuditDto.PaginatedTransactionAuditQueryDto): Pair<Long, List<TransactionAuditRecord>> {
        val filter = Filter.of(query)
        val total =
            with(filter) {
                queries
                    .countFiltered(
                        employeeId,
                        employeeNumber,
                        operation,
                        entityType,
                        entityId,
                        entityNamePattern,
                        fromDate,
                        toDate,
                        searchPattern,
                        amountMin,
                        amountMax,
                        authorizationType,
                    ).executeAsOne()
            }
        val rows =
            with(filter) {
                queries
                    .pageFiltered(
                        employeeId,
                        employeeNumber,
                        operation,
                        entityType,
                        entityId,
                        entityNamePattern,
                        fromDate,
                        toDate,
                        searchPattern,
                        amountMin,
                        amountMax,
                        authorizationType,
                        query.pageSize.toLong(),
                        (query.page * query.pageSize).toLong(),
                        ::toRecord,
                    ).executeAsList()
            }
        return total to rows
    }

    @Suppress("LongParameterList")
    private fun toRecord(
        id: Long,
        transactionId: String,
        employeeId: String,
        employeeNumber: String,
        authorizationType: String,
        authorizingManagerId: String?,
        authorizingManagerName: String?,
        operation: String,
        entityType: String,
        entityId: String,
        entityName: String?,
        beforeState: String?,
        afterState: String?,
        changesSummary: String?,
        deviceId: String?,
        ipAddress: String?,
        reason: String?,
        amountImpact: Decimal?,
        currencyCode: String,
        metadata: String?,
        timestamp: String,
        fiscalRecordId: String?,
        traceId: String?,
        createdAt: String,
    ) = TransactionAuditRecord(
        id,
        transactionId,
        employeeId,
        employeeNumber,
        authorizationType,
        authorizingManagerId,
        authorizingManagerName,
        operation,
        entityType,
        entityId,
        entityName,
        beforeState,
        afterState,
        changesSummary,
        deviceId,
        ipAddress,
        reason,
        amountImpact,
        currencyCode,
        metadata,
        timestamp,
        fiscalRecordId,
        traceId,
        createdAt,
    )

    /**
     * The query DTO as bound parameters: null means "no filter". The amount bounds are query *bounds*, not
     * stored money: SQLDelight types them REAL (see TransactionAudit.sq), and a Double carries a 2-decimal bound exactly
     * enough for the comparison.
     */
    private class Filter(
        val employeeId: String?,
        val employeeNumber: String?,
        val operation: String?,
        val entityType: String?,
        val entityId: String?,
        val entityNamePattern: String?,
        val fromDate: String?,
        val toDate: String?,
        val searchPattern: String?,
        val amountMin: Double?,
        val amountMax: Double?,
        val authorizationType: String?,
    ) {
        companion object {
            fun of(query: TransactionAuditDto.PaginatedTransactionAuditQueryDto) =
                Filter(
                    employeeId = query.employeeId,
                    employeeNumber = query.employeeNumber,
                    operation = query.operation,
                    entityType = query.entityType,
                    entityId = query.entityId,
                    entityNamePattern = query.entityName?.let { "%$it%" },
                    fromDate = query.fromDate,
                    toDate = query.toDate,
                    searchPattern = query.search?.takeIf { it.isNotBlank() }?.let { "%${it.lowercase()}%" },
                    amountMin = query.amountMin?.toBigDecimalOrNull()?.toDouble(),
                    amountMax = query.amountMax?.toBigDecimalOrNull()?.toDouble(),
                    authorizationType = query.authorizationType?.takeIf { it.isNotBlank() },
                )
        }
    }
}
