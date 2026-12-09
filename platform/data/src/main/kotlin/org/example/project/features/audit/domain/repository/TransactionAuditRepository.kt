/**
 * Repository interface for transaction audit log data access.
 *
 * Defines data access operations for transaction audit logging.
 * Read side of `transaction_audit_log`; rows are written through AuditWriteRepository.
 *
 * @since 1.0.0
 * @author Generated with Claude Code
 */
package org.example.project.features.audit.domain.repository

import org.example.project.core.domain.dto.audit.TransactionAuditDto
import org.example.project.features.audit.domain.models.TransactionAuditRecord

/**
 * Transaction audit repository interface.
 *
 * Handles data persistence and retrieval for transaction audit logs.
 * Returns plain records; never opens a transaction (services run it inside Transactor.run).
 */
interface TransactionAuditRepository {
    /**
     * Find transaction audit log by transaction ID.
     *
     * @param transactionId Unique transaction identifier
     * @return TransactionAuditRecord or null if not found
     */
    fun findByTransactionId(transactionId: String): TransactionAuditRecord?

    /**
     * Query transaction audit logs with filters.
     *
     * @param query Query parameters for filtering
     * @return List of matching TransactionAuditRecord entries
     */
    fun findByQuery(query: TransactionAuditDto.TransactionAuditQueryDto): List<TransactionAuditRecord>

    /**
     * Get all transaction audit logs for a specific employee.
     *
     * @param employeeId Employee ID
     * @param limit Maximum number of results
     * @return List of TransactionAuditRecord entries
     */
    fun findByEmployee(
        employeeId: String,
        limit: Int = 100,
    ): List<TransactionAuditRecord>

    /**
     * Get all transaction audit logs for a specific entity.
     *
     * @param entityType Entity type
     * @param entityId Entity ID
     * @return List of TransactionAuditRecord entries
     */
    fun findByEntity(
        entityType: String,
        entityId: String,
    ): List<TransactionAuditRecord>

    /**
     * Find transaction audit logs with pagination and filtering.
     *
     * Retrieves a page of logs matching the provided filters,
     * along with the total count for pagination metadata.
     *
     * @param query Paginated query parameters including filters and pagination
     * @return Pair of (totalCount, logs)
     */
    fun findPaginated(query: TransactionAuditDto.PaginatedTransactionAuditQueryDto): Pair<Long, List<TransactionAuditRecord>>
}
