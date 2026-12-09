package org.example.project.utils.log

import org.example.project.core.domain.enums.setup.LogOperation
import org.example.project.core.domain.enums.websocket.ChangeEntityType

/**
 * Helper utility for logging entity operations to EntryLog table.
 *
 * Provides centralized logging functionality for CREATE, UPDATE, DELETE operations
 * to support deletion synchronization across clients and maintain audit trails.
 *
 * @since 1.0.0
 * @author Generated with Claude Code
 */

/**
 * Helper object for logging entity operations to EntryLog table.
 *
 * Provides centralized logging for CREATE, UPDATE, DELETE operations
 * to support deletion synchronization across clients. All repository
 * operations should use this helper to ensure consistent logging.
 *
 * Usage example:
 * ```kotlin
 * // In route handler, wrap service calls with user context:
 * authenticate("auth-jwt") {
 *     post("/api/products") {
 *         val userId = call.principal<JWTPrincipal>()
 *             ?.payload?.getClaim("employeeNumber")?.asLong() ?: 0L
 *
 *         withCurrentUser(userId) {
 *             // All EntryLogHelper calls will automatically use this userId
 *             service.createProduct(request)
 *         }
 *     }
 * }
 *
 * // In repository (userId is automatically extracted):
 * EntryLogHelper.logOperation(
 *     type = ChangeEntityType.PRODUCT,
 *     operation = LogOperation.CREATE,
 *     entityId = product.id.value,
 *     entityName = product.name
 * )
 * ```
 */
object EntryLogHelper {
    /**
     * Log an entity operation.
     *
     * Appends a row to `entry_log` through [AuditBridge.auditor], in the caller's current transaction
     * (must be called inside the caller's `Transactor.run`).
     * Automatically extracts the current user ID from coroutine context if available.
     * This enables deletion synchronization across multiple clients and
     * provides a complete audit trail of all entity modifications.
     *
     * @param type Type of entity (PRODUCT, CATEGORY, RTABLE, etc.)
     * @param operation Operation performed (CREATE, UPDATE, DELETE)
     * @param entityId ID of the affected entity
     * @param entityName Name or description of the entity (max 50 chars)
     * @param message Detailed description of what was done (max 500 chars, optional)
     * @param userId Optional user ID override (defaults to current user from context, or 0 for system)
     */
    fun logOperation(
        type: ChangeEntityType,
        operation: LogOperation,
        entityId: String,
        entityName: String,
        message: String? = null,
        userId: String? = null,
    ) {
        // A malformed id throws, as Employee.findById(UUID.fromString(...)) did; an unknown one logs as
        // the system (the column is a foreign key). Joins the caller's ambient transaction, so the row is
        // atomic with the mutation. Name and message are
        // clipped to 50/500 by the repository.
        AuditBridge.auditor.appendEntryLog(type, operation, entityId, entityName, message, userId)
    }
}
