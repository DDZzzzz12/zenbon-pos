package org.example.project.utils.errorHandling

import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import org.example.project.core.domain.enums.setup.LogOperation
import org.example.project.core.domain.enums.websocket.ChangeEntityType
import org.example.project.db.Transactor
import org.example.project.features.audit.domain.models.AuditActor
import org.example.project.features.audit.domain.models.NewEntryLog
import org.example.project.features.audit.domain.models.NewTransactionAudit
import org.example.project.features.audit.domain.repository.AuditActorLookup
import org.example.project.features.audit.domain.repository.AuditWriteRepository
import org.example.project.features.auth.data.ApprovalAuthorization
import org.example.project.features.auth.data.TemporarySessionStore
import org.example.project.money.Decimal
import org.example.project.utils.formatter.currentTimeStamp
import org.example.project.utils.log.AuditEntityRef
import org.example.project.utils.log.EntryLogConfig
import org.slf4j.Logger
import org.slf4j.LoggerFactory
import java.math.BigDecimal
import java.util.UUID

/**
 * The audit trail of a service operation: the `transaction_audit_log` success and failure rows, and the
 * `entry_log` change-feed rows. The single owner of every audit-row decision: which operations are audited
 * ([shouldAuditOperation]), how a row names its entity, renders its state and stamps its authorization.
 * `ExceptionConverter.catchingThrows` delegates here for every legacy caller.
 *
 * Two modes, split by what the transaction does (plan decision 3):
 * - [audited] opens no transaction; the body opens its own with `tx.run`.
 * - [mutate] runs a non-suspend unit of work in one write transaction and appends its entry-log row in
 *   that same transaction, so the change-feed row commits only with the mutation.
 *
 * The audit rows are written after the operation, each in its own transaction ([Transactor.runIndependent]).
 * That is after the business transaction has ended, so they are independent by structure; should a
 * caller still hold an ambient transaction, `runIndependent` opens a fresh top-level one so the row
 * survives that caller's rollback. An audit-write
 * failure never fails the operation, except the success entry-log row in [mutate] (a missed change-feed
 * row is a permanently missed sync).
 */
class OperationAuditor(
    private val tx: Transactor,
    private val writes: AuditWriteRepository,
    private val actors: AuditActorLookup,
) {
    /**
     * Runs [block] (which opens its own transactions) and writes its audit row: a success row when it
     * returns, a failure row when it throws, after running [undo] once. The exception is rethrown.
     */
    suspend fun <T> audited(
        spec: AuditSpec<T>,
        undo: (suspend () -> Unit)? = null,
        block: suspend () -> T,
    ): T {
        val origin = AuditOrigin.capture()
        val value =
            try {
                block()
            } catch (e: Exception) {
                failed(spec, e, null, origin, undo)
            }
        recordSuccess(spec, value, null, origin)
        return value
    }

    /**
     * Runs [block] in one write transaction together with its [entryLog] row, then writes the success
     * audit row. When [block] (or the entry-log row) throws, the transaction rolls back, [undo] runs once,
     * and the failure audit row and an `ERROR` entry-log row are written, each in its own transaction.
     * The exception is rethrown. Under coroutine debug / `-ea` the rethrown exception may be kotlinx's
     * stack-trace-recovered copy whose `cause` is the original, so callers match by type, not identity.
     */
    suspend fun <T> mutate(
        spec: AuditSpec<T>,
        entryLog: EntryLogConfig<T>,
        undo: (suspend () -> Unit)? = null,
        block: () -> T,
    ): T {
        val origin = AuditOrigin.capture()
        val value =
            try {
                tx.run(write = true) {
                    val result = block()
                    appendEntryLog(entryLog, result, spec.employeeId)
                    result
                }
            } catch (e: Exception) {
                failed(spec, e, entryLog, origin, undo)
            }
        recordSuccess(spec, value, entryLog, origin)
        return value
    }

    /** The failure path of [audited] and [mutate]: undo, the failure rows, the log line, rethrow. */
    private suspend fun <T> failed(
        spec: AuditSpec<T>,
        cause: Exception,
        entryLog: EntryLogConfig<T>?,
        origin: AuditOrigin,
        undo: (suspend () -> Unit)?,
    ): Nothing {
        undo?.invoke()
        recordFailure(spec, cause, entryLog, origin)
        ExceptionConverter.logFailure(cause, spec.context)
        throw cause
    }

    /**
     * Determines if an operation should be audited.
     *
     * Audits critical financial operations and sequence-consuming operations for a complete
     * transaction trail (both success and failure). The manual's Prüfprotokoll table
     * (`kap-15-pruefprotokoll.html`) lists exactly this set; `AuditCallSiteCoverageTest` reads it from here.
     */
    private fun shouldAuditOperation(operation: String?): Boolean {
        if (operation == null) return false

        val criticalOperations =
            setOf(
                "CREATE_BILL",
                "DELETE_BILL",
                // Problem reports leave the building: who published what to GitHub, and the issue number.
                "CREATE_ISSUE_REPORT",
                // Zahlartwechsel: Storno + Neubuchung in one step; one row names both new bills.
                "REBOOK_BILL",
                "CREATE_ORDER",
                "DELETE_ORDER",
                "CANCEL_ORDER_ITEMS",
                "TRANSFER_ORDER_ITEMS",
                "TRANSFER_TABLE",
                "DELETE_TABLE_SESSION",
                "CREATE_VOUCHER",
                "REDEEM_VOUCHER",
                "CREATE_PAYMENT",
                "REFUND_PAYMENT",
                "CREATE_REPORT",
                "CREATE_CASH_BOOK_ENTRY",
                "CORRECT_CASH_BOOK_ENTRY",
                "REPLACE_CASH_BOOK_DOCUMENT",
                "LINK_CASH_BOOK_DOCUMENT",
                "UNLINK_CASH_BOOK_DOCUMENT",
                // admin20 NOTE-C: a Geldtransit moves cash between two books (two signed legs) and
                // left no row. The row names the pair's shared transfer id.
                "CREATE_CASH_TRANSFER",
                // Which till signs the closing's cash movements; decides whose TSE client carries them.
                "SET_CASH_BOOK_SIGNING_TERMINAL",
                "REVERSE_CASH_TRANSFER",
                // F51: cash handed from the drawer to an employee as their tip, after the closing —
                // a signed Kassenbuch withdrawal. The row names the withdrawal's header and Beleg.
                "PAY_OUT_EMPLOYEE_TIP",
                "REVERSE_EMPLOYEE_TIP_PAYOUT",
                // F59 option C: a tip settled by bank transfer / payroll. No cash moves and no
                // Kassenbuch entry exists, so this row is the only trace outside the payout table.
                "SETTLE_EMPLOYEE_TIP_BANK_PAYROLL",
                "REVERSE_EMPLOYEE_TIP_SETTLEMENT",
                // T9-12: cancelling an issued outgoing invoice (§ 14 Gutschrift) and undoing a
                // Zuordnung. The allocation row is hard-deleted, so this is its only trace.
                "CANCEL_SALES_INVOICE",
                "REVERSE_ALLOCATION",
                // T9-19: a Beleg's incoming invoice is never deleted, it is cancelled by a
                // correction (Gegenbuchung). The row names who did it, when, and why.
                "CANCEL_INCOMING_INVOICE",
                // emu20 NOTE-p: staff changes decide who may do what at the till (role, permission
                // group, deactivation). Audited on success and on refusal (a 403 for conferring
                // capabilities the actor lacks writes a FAILED row naming the target employee).
                "CREATE_EMPLOYEE",
                "UPDATE_EMPLOYEE",
                "ASSIGN_PERMISSION_GROUP",
                "DEACTIVATE_EMPLOYEE",
                // F68: a retired terminal's client ID removed from the TSE. Permanent for that client
                // until it is registered again, and invisible in the TSE's own log as a receipt event.
                "DEREGISTER_TSE_CLIENT",
                // QA rt14: taking a terminal out of service and back decides which till may sign;
                // neither left a row. The row names the terminal and its client id.
                "DEACTIVATE_TERMINAL",
                "REACTIVATE_TERMINAL",
                // Browser stations: this setting decides whether a browser tab may act as a till
                // (pair, sign in, sell). The row names the shop; the state holds the new roles.
                "UPDATE_BROWSER_STATIONS",
                // Web access: the API-documentation switch and the default page for /. The row names
                // the shop; the state holds both values.
                "UPDATE_WEB_ACCESS",
                // QA rt14: the TSE archive register decides which archives a DSFinV-K package ships for
                // a period erased from the TSE. The row names the register entry, or the file on refusal.
                "REGISTER_TSE_ARCHIVE",
                "CLOCK_IN",
                "CLOCK_OUT",
                "START_BREAK",
                "END_BREAK",
                "CREATE_MANUAL_TIME_ENTRY",
                "DELETE_TIME_ENTRY",
            )

        return operation.uppercase() in criticalOperations
    }

    /**
     * Writes the success audit row of [value] when [spec]'s operation is audited, in its own
     * transaction. Never throws: an audit-write failure is logged, not propagated.
     *
     * Cancellation of the caller must not suppress the row: the write runs in [NonCancellable]. The legacy
     * code wrote it under `runBlocking` (a fresh root job), and an auditor reads these rows to explain
     * gaps in the bill/document number sequences, so a lost row after a committed mutation is a gap
     * nobody can explain.
     *
     * @param entryLog The entry-log config the call supplies, if any: the second source of the entity name
     */
    internal suspend fun <T> recordSuccess(
        spec: AuditSpec<T>,
        value: T,
        entryLog: EntryLogConfig<T>?,
        origin: AuditOrigin,
    ) {
        if (!shouldAuditOperation(spec.operation)) return
        // Resolved before the write so a throwing lambda degrades this row to UNKNOWN rather than losing
        // it to the write's catch-all.
        val entity = resolveAuditEntity(value, spec.auditEntity, entryLog, spec.operation)
        val stateJson = renderAuditState(value, spec.auditState, spec.operation)
        try {
            val entityInfo = extractEntityInfo(value).let { if (stateJson != null) it.copy(stateJson = stateJson) else it }
            // NonCancellable: a cancelled caller must not lose the row (see the recordSuccess KDoc).
            withContext(NonCancellable) {
                tx.runIndependent {
                    val audit = resolveAuditContext(spec.employeeId, spec.deviceId, origin.approval)
                    writes.insertTransactionAudit(
                        NewTransactionAudit(
                            transactionId = UUID.randomUUID().toString(),
                            employeeId = audit.actor?.id.toString(),
                            employeeNumber = audit.actor?.employeeNumber ?: "UNKNOWN",
                            authorizationType = audit.authorization.type,
                            authorizingManagerId = audit.authorization.managerId,
                            authorizingManagerName = audit.authorization.managerName,
                            operation = spec.operation ?: "UNKNOWN",
                            entityType = spec.entityType ?: "UNKNOWN",
                            entityId = entity?.id ?: "UNKNOWN",
                            // The repository clips entity_name (varchar 255) and fiscal_record_id (varchar
                            // 100): an overflow would otherwise throw into the catch-all and lose the row.
                            entityName = entity?.name ?: "Successful operation",
                            beforeState = null,
                            afterState = entityInfo.stateJson,
                            changesSummary = "SUCCESS: ${spec.operation ?: "Operation"} completed successfully",
                            deviceId = audit.deviceColumn,
                            ipAddress = null,
                            reason = "Success",
                            amountImpact = entityInfo.amount?.let { Decimal.parse(it.toPlainString()) },
                            currencyCode = "EUR",
                            metadata = buildSuccessMetadata(spec.context),
                            timestamp = currentTimeStamp().toString(),
                            fiscalRecordId = entity?.fiscalRecordId,
                            traceId = origin.traceId,
                            createdAt = currentTimeStamp().toString(),
                        ),
                    )
                }
            }
            logger.debug("Success audit log created for operation: ${spec.operation}")
        } catch (auditError: Exception) {
            logger.error("Failed to create success audit log", auditError)
        }
    }

    /**
     * Writes the failure rows of [throwable]: the failure audit row when [spec]'s operation is audited,
     * and, with an [entryLog], the `ERROR` entry-log row. Each in its own transaction; never throws.
     * Cancellation of the caller does not suppress the rows (see [recordSuccess]): the FAILED row is what
     * explains a sequence gap to an auditor.
     */
    internal suspend fun <T> recordFailure(
        spec: AuditSpec<T>,
        throwable: Throwable,
        entryLog: EntryLogConfig<T>?,
        origin: AuditOrigin,
    ) {
        logger.debug("Exception in operation=${spec.operation}: ${throwable::class.simpleName}", throwable)
        if (shouldAuditOperation(spec.operation)) writeFailureRow(spec, throwable, origin)
        if (entryLog != null) writeErrorEntryLog(throwable, spec, entryLog)
    }

    /**
     * Appends one `entry_log` row in the CALLER's current transaction. The employee is resolved by id: a
     * malformed id throws (and rolls the caller back), an unknown one logs as the system (the column is a
     * foreign key). `EntryLogHelper.logOperation` delegates here.
     */
    internal fun appendEntryLog(
        type: ChangeEntityType,
        operation: LogOperation,
        entityId: String,
        entityName: String,
        message: String?,
        userId: String?,
    ) {
        val employeeId = userId?.let { UUID.fromString(it) }?.let { actors.employeeByIdOrNumber(it.toString())?.id }
        writes.insertEntryLog(NewEntryLog(type, operation, entityId, entityName, message, employeeId))
    }

    /** [appendEntryLog] for the success of an operation configured by [config]; must run inside its transaction. */
    internal fun <T> appendEntryLog(
        config: EntryLogConfig<T>,
        data: T,
        employeeId: String?,
    ) {
        val logData = config.extractLogData(data)
        appendEntryLog(config.logType, config.logOperation, logData.entityId, logData.entityName, logData.message, employeeId)
        logger.debug("Entry log created: ${config.logType} ${config.logOperation}")
    }

    /**
     * The failure audit row: created for a failed audited operation to keep the transaction history
     * complete and explain sequence gaps in auto-increment fields.
     */
    private suspend fun <T> writeFailureRow(
        spec: AuditSpec<T>,
        throwable: Throwable,
        origin: AuditOrigin,
    ) {
        try {
            // NonCancellable: a cancelled caller must not lose the row (see the recordSuccess KDoc).
            withContext(NonCancellable) {
                tx.runIndependent {
                    val audit = resolveAuditContext(spec.employeeId, spec.deviceId, origin.approval)
                    writes.insertTransactionAudit(
                        NewTransactionAudit(
                            transactionId = UUID.randomUUID().toString(),
                            employeeId = audit.actor?.id.toString(),
                            employeeNumber = audit.actor?.employeeNumber ?: "UNKNOWN",
                            authorizationType = audit.authorization.type,
                            authorizingManagerId = audit.authorization.managerId,
                            authorizingManagerName = audit.authorization.managerName,
                            operation = spec.operation ?: "UNKNOWN",
                            entityType = spec.entityType ?: "UNKNOWN",
                            entityId = spec.failedEntityId ?: ExceptionConverter.FAILED_ENTITY_ID,
                            entityName = ExceptionConverter.FAILED_ENTITY_NAME,
                            beforeState = null,
                            afterState = null,
                            changesSummary = buildErrorSummary(throwable, spec.context),
                            deviceId = audit.deviceColumn,
                            ipAddress = null,
                            reason = "ERROR: ${throwable::class.simpleName}: ${throwable.message}",
                            // No financial impact for failed operations
                            amountImpact = null,
                            currencyCode = "EUR",
                            metadata = buildErrorMetadata(throwable, spec.context),
                            timestamp = currentTimeStamp().toString(),
                            fiscalRecordId = null,
                            traceId = origin.traceId,
                            createdAt = currentTimeStamp().toString(),
                        ),
                    )
                }
            }
            logger.info("Error audit log created for failed operation: ${spec.operation}")
        } catch (auditError: Exception) {
            logger.error("Failed to create error audit log", auditError)
        }
    }

    /**
     * The `ERROR` entry-log row of a failed operation configured by [config]: the intended operation and
     * the error are in its name and message. Its id is the first non-employee parameter of the context.
     */
    private suspend fun <T> writeErrorEntryLog(
        cause: Throwable,
        spec: AuditSpec<T>,
        config: EntryLogConfig<T>,
    ) {
        try {
            val message = cause.message ?: cause::class.simpleName ?: "unknown error"
            // NonCancellable: a cancelled caller must not lose the row (see the recordSuccess KDoc).
            withContext(NonCancellable) {
                tx.runIndependent {
                    appendEntryLog(
                        type = config.logType,
                        operation = LogOperation.ERROR,
                        entityId = extractEntityIdFromContext(spec.context) ?: "FAILED",
                        entityName = "FAILED ${config.logOperation.name}",
                        message = "${config.logOperation.name} failed: $message",
                        userId = spec.employeeId,
                    )
                }
            }
            logger.debug("Error entry log created: {} {} failed", config.logType, config.logOperation)
        } catch (e: Exception) {
            logger.error("Failed to create error entry log for ${config.logType} ${config.logOperation}", e)
        }
    }

    /**
     * Stamps the three authorization columns on an audit row.
     *
     * Without this the row always said `DIRECT` with a NULL manager, which per the column's own
     * documentation asserts that the actor held the authority themselves and no manager was
     * involved — the opposite of what happened when a manager lent a cashier `BILL_VOID` and the
     * cashier then voided the bill.
     *
     * **The actor is deliberately unchanged.** A step-up is a union, not a substitution: the cashier
     * stays the actor (see `TokenClaimsElevation`, which explains why a Kassennachschau must see that
     * a cashier voided the bill with a manager beside them). This only adds the second name.
     *
     * **What the manager columns mean here, exactly.** The auditor does not know which
     * [org.example.project.core.domain.enums.auth.Capability] the operation required, so what is
     * recorded is *"an elevation approved by this manager was active for this actor on this device
     * at this moment"* — NOT *"this elevation authorised this specific action"*. The cashier may
     * have held the authority for this particular action all along and never needed the step-up.
     * Do not read the column as proof that the manager approved this operation.
     *
     * **A remote approval is different, and outranks an elevation.** [ApprovalAuthorization] is
     * installed by `DeferredActionExecutor` around the one action a manager approved, so for
     * `APPROVAL_REQUEST` the manager columns DO mean *"this manager approved this operation"*.
     * Before it was read here, a manager-approved Storno was written as the cashier's own `DIRECT`
     * authority (E2E-2026-09-20 round 2, R2-1).
     *
     * @param elevation The step-up in force, from [TemporarySessionStore.activeElevationFor], or null
     * @param approval The remote approval this action runs under, or null
     * @param approverName The approving manager's name, resolved by [approverNameFor] before the row
     *   is created
     */
    private fun authorizationFor(
        elevation: TemporarySessionStore.SessionInfo?,
        approval: ApprovalAuthorization?,
        approverName: String?,
    ): Authorization {
        if (approval != null) return Authorization("APPROVAL_REQUEST", approval.managerId, approverName)
        return Authorization(
            type = if (elevation == null) "DIRECT" else "TEMPORARY_SESSION",
            managerId = elevation?.managerId,
            managerName = elevation?.managerName,
        )
    }

    /**
     * Who, where and under whose authority an audit row was acted: the actor (by id or employee number),
     * the device column (the paired terminal's TSE client id, else the raw device id) and the
     * authorization columns. Runs inside the audit row's own transaction.
     *
     * A FAILED action under an elevation is still something the manager's approval was standing behind —
     * an auditor asking "what did this manager authorise" must see the attempts, not only the successes —
     * so the failure row resolves the elevation exactly as the success row does.
     */
    private fun resolveAuditContext(
        employeeId: String?,
        deviceId: String?,
        approval: ApprovalAuthorization?,
    ): AuditContext {
        val actor = employeeId?.let { actors.employeeByIdOrNumber(it) }
        val clientId = deviceId?.let { actors.terminalClientIdForDevice(it) }
        val elevation =
            TemporarySessionStore.activeElevationFor(employeeId = employeeId, deviceId = deviceId)
                ?: TemporarySessionStore.stationOverrideActedBy(employeeId = employeeId, deviceId = deviceId)
        return AuditContext(
            actor = actor,
            deviceColumn = clientId ?: deviceId,
            authorization = authorizationFor(elevation, approval, approverNameFor(approval)),
        )
    }

    /**
     * The approving manager's name, as a temporary session would record it (`Employee.fullName`).
     * The approval route claims a request with the manager's id only, so the name is usually
     * resolved here. Must run inside a transaction. Only an id resolves: the approval names the manager
     * by id, never by number.
     */
    private fun approverNameFor(approval: ApprovalAuthorization?): String? {
        approval ?: return null
        approval.managerName?.let { return it }
        runCatching { UUID.fromString(approval.managerId) }.getOrNull() ?: return null
        return actors.employeeByIdOrNumber(approval.managerId)?.fullName
    }

    /** Human-readable summary of a failure, for the failure row's `changes_summary`. */
    private fun buildErrorSummary(
        throwable: Throwable,
        context: String?,
    ): String =
        buildString {
            append("FAILED: ${throwable::class.simpleName}")
            if (context != null) {
                append(" in $context")
            }
            append("\nMessage: ${throwable.message}")
            append("\nThis explains a potential gap in auto-increment sequences (bill_sequence, order_sequence, etc.)")
        }

    /** JSON metadata of a failure, for the failure row's `metadata`. */
    private fun buildErrorMetadata(
        throwable: Throwable,
        context: String?,
    ): String =
        """
        {
          "error_class": "${throwable::class.qualifiedName}",
          "error_message": "${throwable.message?.replace("\"", "\\\"")}",
          "context": "${context ?: "null"}",
          "stack_trace_summary": "${throwable.stackTraceToString().take(500).replace("\"", "\\\"").replace("\n", "\\n")}",
          "note": "This audit entry explains why a sequence value was consumed but no entity was created"
        }
        """.trimIndent()

    /**
     * Extracts a meaningful entity ID from a context string.
     *
     * Parses context strings like "createProduct(employeeId=abc)" or
     * "deleteVatRate(vatId=V1, employeeId=abc)" to find the first
     * non-employeeId parameter value.
     */
    private fun extractEntityIdFromContext(context: String?): String? {
        if (context == null) return null
        val paramPattern = """(\w+)=([^,)]+)""".toRegex()
        return paramPattern
            .findAll(context)
            .firstOrNull { it.groupValues[1] !in setOf("employeeId", "userId") }
            ?.groupValues
            ?.get(2)
    }

    /**
     * Who names the entity, in order: the call site's own lambda, then the `EntryLogConfig` it
     * already supplies, then nothing.
     *
     * Reflection is deliberately NOT a tier. [extractEntityInfo] runs TWO independent member scans
     * — the id from a member named `id`, `billNumber` or `orderId`, the name from one named
     * `billNumber`, `orderNumber` or `name` — and calls whichever it finds first. On a DTO whose
     * `id` belongs to something else that writes a confidently wrong entity id, and because the two
     * scans are separate they can even name different entities in one row. In an audit trail a
     * wrong identifier is worse than a missing one: `UNKNOWN` is visibly absent, a wrong id
     * silently points at another record.
     *
     * @param value The successful operation result
     * @param auditEntity The call site's own naming lambda, if it declared one. Its return type is
     *   nullable so a call with nothing to name can say so: a null falls through to the next tier
     *   silently, since `onFailure` fires only on a genuine failure, while a throw is warned about.
     * @param entryLogConfig The entry-log config the call site already supplies, if any
     * @param operation The audited operation name, for the log line when a source throws
     * @return The resolved entity, or null when no source names one
     */
    private fun <T> resolveAuditEntity(
        value: T,
        auditEntity: ((T) -> AuditEntityRef?)?,
        entryLogConfig: EntryLogConfig<T>?,
        operation: String?,
    ): AuditEntityRef? {
        auditEntity?.let { extract ->
            runCatching { extract(value) }
                .onFailure {
                    logger.warn(
                        "auditEntity lambda threw for operation=$operation; " +
                            "falling back to the entry-log config if present, otherwise UNKNOWN",
                        it,
                    )
                }.getOrNull()
                ?.let { return it }
        }
        entryLogConfig?.let { config ->
            // NOTE: this runs extractLogData a SECOND time, outside the transaction the entry-log row was
            // written in. A lambda touching a lazily loaded value would resolve there and throw here.
            // mapCatching, NOT map: the ref is built here rather than inside a call-site lambda, so its
            // init guard's IllegalArgumentException must degrade the ROW, never fail an operation that
            // has already committed.
            runCatching { config.extractLogData(value) }
                .mapCatching { logData -> AuditEntityRef(id = logData.entityId, name = logData.entityName) }
                .onFailure {
                    logger.warn(
                        "the entry-log config could not name the audit entity for " +
                            "operation=$operation; the audit row will say UNKNOWN",
                        it,
                    )
                }.getOrNull()
                ?.let { return it }
        }
        return null
    }

    /** The call site's JSON `after_state` for [value], or null (→ `toString()`) when absent or when it throws. */
    private fun <T> renderAuditState(
        value: T,
        auditState: ((T) -> String)?,
        operation: String?,
    ): String? =
        auditState?.let { render ->
            runCatching { render(value) }
                .onFailure { logger.warn("the audit state of operation=$operation could not be rendered; after_state falls back to toString()", it) }
                .getOrNull()
        }

    /**
     * Extracts the amount and the state snapshot from result data by reflection. Its id and name are
     * NOT used to name the entity (see [resolveAuditEntity]).
     */
    private fun <T> extractEntityInfo(data: T): EntityInfo =
        try {
            val dataClass = data!!::class
            val id =
                dataClass.members
                    .firstOrNull { it.name == "id" || it.name == "billNumber" || it.name == "orderId" }
                    ?.call(data)
                    ?.toString()
            val name =
                dataClass.members
                    .firstOrNull { it.name == "billNumber" || it.name == "orderNumber" || it.name == "name" }
                    ?.call(data)
                    ?.toString()
            val amount =
                dataClass.members
                    .firstOrNull { it.name == "billAmount" || it.name == "totalAmount" || it.name == "amount" || it.name == "amountImpact" }
                    ?.call(data)
                    ?.let {
                        when (it) {
                            is Double -> BigDecimal.valueOf(it)
                            is BigDecimal -> it
                            else -> null
                        }
                    }
            EntityInfo(
                id = id,
                name = name,
                amount = amount,
                // A Unit result has no state; its toString() ("kotlin.Unit") is not one (emu21 NOTE-u).
                stateJson = if (data is Unit) null else data.toString(),
            )
        } catch (e: Exception) {
            logger.warn("Failed to extract entity info from result data", e)
            EntityInfo(null, null, null, null)
        }

    /**
     * JSON metadata of a success row.
     *
     * **It must not restate the entity's id or name.** It used to emit `entity_id`/`entity_name` from
     * the REFLECTED [EntityInfo] while the columns beside it carried the call site's declared answer, so
     * a value the design forbids was still recorded one field over. The typed `entity_id`/`entity_name`
     * columns carry both; a duplicate that can disagree is worse than no copy at all.
     */
    private fun buildSuccessMetadata(context: String?): String =
        """
        {
          "context": "${context ?: "null"}",
          "note": "Successful operation - confirms sequence usage and entity creation"
        }
        """.trimIndent()

    /** The three authorization columns of an audit row, from [authorizationFor]. */
    private data class Authorization(
        val type: String,
        val managerId: String?,
        val managerName: String?,
    )

    /** The actor, device and authorization columns of an audit row, from [resolveAuditContext]. */
    private data class AuditContext(
        val actor: AuditActor?,
        val deviceColumn: String?,
        val authorization: Authorization,
    )

    /** What [extractEntityInfo] reads from a result. */
    private data class EntityInfo(
        val id: String?,
        val name: String?,
        val amount: BigDecimal?,
        val stateJson: String?,
    )

    private companion object {
        /**
         * The audit trail keeps the one log category it always had, `ExceptionConverter`'s, so the log
         * filters an operator set up and the tests that capture it see the same lines for legacy and
         * migrated callers alike.
         */
        val logger: Logger = LoggerFactory.getLogger(ExceptionConverter::class.java)
    }
}
