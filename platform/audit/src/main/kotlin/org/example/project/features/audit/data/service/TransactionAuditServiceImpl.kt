/**
 * Implementation of TransactionAuditService.
 *
 * Throws [PosException] on errors; the global StatusPages handler converts to
 * application/problem+json. Migrated from Result<T, Error> in Stage B Batch 9.
 */
package org.example.project.features.audit.data.service

import io.ktor.http.HttpStatusCode
import kotlinx.serialization.json.Json
import org.example.project.core.domain.dto.ApiResponseDto
import org.example.project.core.domain.dto.audit.TransactionAuditDto
import org.example.project.core.error.PosErrorCode
import org.example.project.db.Transactor
import org.example.project.features.audit.domain.repository.AuditWriteRepository
import org.example.project.features.audit.domain.repository.TransactionAuditRepository
import org.example.project.features.audit.domain.service.TransactionAuditService
import org.example.project.features.audit.mapper.toDto
import org.example.project.infrastructure.errors.PosException
import org.slf4j.LoggerFactory
import kotlin.math.ceil
import kotlin.time.ExperimentalTime

/**
 * Transaction audit service implementation.
 *
 * @param repository Read side of the audit log
 * @param writes Write side: rows are appended through it, never through [repository]
 * @param tx Transactor; every database step of this service runs inside it
 * @param json JSON serializer for encoding state objects (injected from DI)
 */
@OptIn(ExperimentalTime::class)
class TransactionAuditServiceImpl(
    private val repository: TransactionAuditRepository,
    private val writes: AuditWriteRepository,
    private val tx: Transactor,
    private val json: Json,
) : TransactionAuditService {
    private val logger = LoggerFactory.getLogger(TransactionAuditServiceImpl::class.java)

    override suspend fun logTransaction(
        employeeId: String,
        employeeName: String?,
        employeeNumber: String,
        authorizationType: String,
        authorizingManagerId: String,
        operation: String,
        entityType: String,
        entityId: String,
        entityName: String?,
        beforeState: Any?,
        afterState: Any?,
        deviceId: String?,
        ipAddress: String?,
        reason: String?,
        fiscalRecordId: String?,
        metadata: Map<String, Any>?,
        traceId: String?,
    ): String {
        logger.info(
            "logTransaction: operation={}, entityType={}, entityId={}, employeeId={}",
            operation,
            entityType,
            entityId,
            employeeId,
        )

        val row =
            TransactionAuditRows.build(
                TransactionAuditEntry(
                    employeeId = employeeId,
                    employeeName = employeeName,
                    employeeNumber = employeeNumber,
                    authorizationType = authorizationType,
                    authorizingManagerId = authorizingManagerId,
                    operation = operation,
                    entityType = entityType,
                    entityId = entityId,
                    entityName = entityName,
                    beforeState = beforeState,
                    afterState = afterState,
                    deviceId = deviceId,
                    ipAddress = ipAddress,
                    reason = reason,
                    fiscalRecordId = fiscalRecordId,
                    metadata = metadata,
                    traceId = traceId,
                ),
                json,
            )
        tx.run(write = true) { writes.insertTransactionAudit(row) }

        logger.info("logTransaction: created transactionId={}", row.transactionId)
        return row.transactionId
    }

    override suspend fun getTransactionLogs(query: TransactionAuditDto.TransactionAuditQueryDto): List<TransactionAuditDto.TransactionAuditLogDto> {
        logger.debug("getTransactionLogs: querying transaction logs")
        return tx.run(write = false) {
            repository.findByQuery(query).map { it.toDto() }
        }
    }

    override suspend fun getTransactionById(transactionId: String): TransactionAuditDto.TransactionAuditLogDto =
        tx.run(write = false) {
            val log =
                repository.findByTransactionId(transactionId)
                    ?: throw transactionLogNotFound(transactionId)
            log.toDto()
        }

    override suspend fun getEmployeeTransactions(
        employeeId: String,
        limit: Int,
    ): List<TransactionAuditDto.TransactionAuditLogDto> {
        logger.debug("getEmployeeTransactions: employeeId={}, limit={}", employeeId, limit)
        return tx.run(write = false) {
            repository.findByEmployee(employeeId, limit).map { it.toDto() }
        }
    }

    override suspend fun getEntityTransactions(
        entityType: String,
        entityId: String,
    ): List<TransactionAuditDto.TransactionAuditLogDto> {
        logger.debug("getEntityTransactions: entityType={}, entityId={}", entityType, entityId)
        return tx.run(write = false) {
            repository.findByEntity(entityType, entityId).map { it.toDto() }
        }
    }

    override suspend fun getPaginatedTransactionLogs(
        query: TransactionAuditDto.PaginatedTransactionAuditQueryDto,
    ): TransactionAuditDto.PaginatedTransactionAuditResponseDto {
        logger.debug("getPaginatedTransactionLogs: page={}, pageSize={}", query.page, query.pageSize)
        return tx.run(write = false) {
            val (totalItems, logs) = repository.findPaginated(query)
            val dtos = logs.map { it.toDto() }
            val pagination = buildPaginationInfo(query.page, query.pageSize, totalItems)
            TransactionAuditDto.PaginatedTransactionAuditResponseDto(
                logs = dtos,
                pagination = pagination,
            )
        }
    }

    /**
     * Build pagination info from page, size, and total items.
     */
    private fun buildPaginationInfo(
        page: Int,
        pageSize: Int,
        totalItems: Long,
    ): ApiResponseDto.PaginationInfo {
        val totalPages = if (totalItems == 0L) 0 else ceil(totalItems.toDouble() / pageSize).toInt()
        return ApiResponseDto.PaginationInfo(
            currentPage = page,
            pageSize = pageSize,
            totalItems = totalItems,
            totalPages = totalPages,
            hasNext = page < totalPages - 1,
            hasPrevious = page > 0,
        )
    }

    private fun transactionLogNotFound(id: String) =
        PosException(
            PosErrorCode.TRANSACTION_LOG_NOT_FOUND,
            HttpStatusCode.NotFound,
            "TransactionAuditLog not found: $id",
        )
}
