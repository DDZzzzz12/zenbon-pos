/**
 * Exception conversion utilities — audit-log side effects only.
 *
 * Stage C Phase 3: this object used to convert Throwable → DataError.
 * After all services migrated to throws-style PosException, the typed
 * DataError return became unused. The remaining logic is the audit /
 * entry-log side effect, retained as a wrapper around suspend blocks
 * via [catchingThrows].
 *
 * @since 1.0.0
 * @author Generated with Claude Code
 */
package org.example.project.utils.errorHandling

import org.example.project.core.domain.enums.setup.LogOperation
import org.example.project.core.domain.enums.websocket.ChangeEntityType
import org.example.project.infrastructure.errors.PosException
import org.example.project.utils.log.AuditBridge
import org.example.project.utils.log.AuditEntityRef
import org.example.project.utils.log.EntryLogHelper
import org.slf4j.Logger
import org.slf4j.LoggerFactory

/**
 * The legacy audit wrapper. [catchingThrows] runs a suspend block and delegates every audit-row decision
 * and write to the [OperationAuditor] the boot installed ([AuditBridge.auditor]); it opens no transaction
 * of its own. An operation whose `entry_log` row must commit with its mutation uses
 * [OperationAuditor.mutate] instead. What stays here is the legacy wrap and the slf4j logging policy for a
 * failed operation ([logFailure]), which [OperationAuditor] uses too.
 */
object ExceptionConverter {
    private val logger: Logger = LoggerFactory.getLogger(ExceptionConverter::class.java)

    /**
     * The `entityId` of a failed audit row whose call site cannot name the entity it acted on.
     * Mirrored in shared-ui's `AuditRowHeadline`, which cannot depend on platform-data.
     */
    const val FAILED_ENTITY_ID = "FAILED"

    /**
     * The `entityName` of EVERY failed audit row — the failure marker that holds even when the row
     * names its entity (see `catchingThrows(failedEntityId = ...)`). Mirrored in `AuditRowHeadline`.
     */
    const val FAILED_ENTITY_NAME = "Operation failed due to error"

    /** Append one CRUD change-feed row in the CURRENT transaction. Must be called inside the caller's transaction. */
    fun recordCrudLog(
        type: ChangeEntityType,
        operation: LogOperation,
        entityId: String,
        entityName: String,
        message: String? = null,
        employeeId: String? = null,
    ) = EntryLogHelper.logOperation(type, operation, entityId, entityName, message, employeeId)

    /**
     * Throwing variant — wraps a suspend block with the audit-log + undoBlock
     * side effects but lets exceptions propagate. Successful results are still
     * recorded for audit logging.
     *
     * @param auditEntity Names the entity this operation acted on, for the audit row. Its return is
     *   **nullable**, and that is how a call site says "I cannot name this": returning null degrades
     *   the row to `UNKNOWN` quietly; the auditor warns only when the lambda THROWS. Use null on a
     *   normal success path whose result carries no identifier — `transferTable`'s item-transfer
     *   branch, where the items moved into the target's session and the response never carries its
     *   id. Keep throwing for genuine failure: that is logged at WARN with the stack trace, and a
     *   routine outcome routed through it makes the warning meaningless.
     * @param failedEntityId The id of the entity the operation acts on, when it is known BEFORE the
     *   block runs (a cancel names the invoice it cancels). A failed row then records it as its
     *   `entityId` instead of the [FAILED_ENTITY_ID] placeholder, so a refused attempt shows up in
     *   that entity's audit trail. The row still reads as a failure through [FAILED_ENTITY_NAME] and
     *   its `ERROR:` reason. Leave it null where no id exists before the operation (a create).
     * @param auditState Renders the success row's `after_state` as JSON. Without it the column holds
     *   the result's `toString()`, which for an internal carrier class is a Kotlin dump, not JSON. A
     *   throwing renderer degrades to that fallback rather than losing the row.
     */
    suspend fun <T> catchingThrows(
        context: String? = null,
        employeeId: String? = null,
        operation: String? = null,
        entityType: String? = null,
        deviceId: String? = null,
        auditEntity: ((T) -> AuditEntityRef?)? = null,
        undoBlock: (suspend () -> Unit)? = null,
        failedEntityId: String? = null,
        auditState: ((T) -> String)? = null,
        block: suspend () -> T,
    ): T {
        // Captured HERE, on the request thread and coroutine: MDC is thread-local and the audit rows are
        // written in their own transactions, which run on another dispatcher and do not carry the
        // remote approval of this coroutine's context.
        val origin = AuditOrigin.capture()
        val spec = AuditSpec(context, employeeId, operation, entityType, deviceId, auditEntity, failedEntityId, auditState)
        val auditor = AuditBridge.auditor
        try {
            val value = block()
            // The audit row is written in its OWN transaction (runIndependent, a fresh top-level
            // one) so it survives even if the caller's ambient transaction rolls back.
            auditor.recordSuccess(spec, value, null, origin)
            return value
        } catch (e: Exception) {
            undoBlock?.invoke()
            auditor.recordFailure(spec, e, null, origin)
            logFailure(e, context)
            throw e
        }
    }

    /**
     * The slf4j line for a failed operation; the single owner of that policy, for [catchingThrows] and
     * [OperationAuditor]. Same policy as StatusPages.logOutcome (E2E-2026-09-15 N12): a 4xx is an
     * expected, client-correctable outcome. Logging it at ERROR with a stack trace put ordinary
     * business-rule refusals (occupied table, reused pairing code) into error.log (E2E-2026-09-18 #2).
     * INFO keeps the trace id and code in the main log without a trace.
     */
    internal fun logFailure(
        throwable: Throwable,
        context: String?,
    ) {
        when (throwable) {
            is PosException ->
                if (throwable.httpStatus.value < 500) {
                    logger.info(
                        "Rejected{}: {} {} — {}",
                        contextSuffix(context),
                        throwable.code.name,
                        throwable.httpStatus.value,
                        throwable.message,
                    )
                } else {
                    logger.error("Exception${contextSuffix(context)}", throwable)
                }
            is IllegalArgumentException -> logger.warn("Illegal argument${contextSuffix(context)}: ${throwable.message}", throwable)
            is IllegalStateException -> logger.warn("Illegal state${contextSuffix(context)}: ${throwable.message}", throwable)
            else -> logger.error("Exception${contextSuffix(context)}", throwable)
        }
    }

    /** `" in <context>"`, or empty without a context. */
    private fun contextSuffix(context: String?): String = if (context != null) " in $context" else ""
}
