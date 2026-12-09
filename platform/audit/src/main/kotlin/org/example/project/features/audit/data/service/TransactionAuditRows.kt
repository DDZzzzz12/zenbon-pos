package org.example.project.features.audit.data.service

import kotlinx.serialization.json.Json
import org.example.project.features.audit.domain.models.NewTransactionAudit
import org.example.project.utils.formatter.currentTimeStamp
import java.util.UUID

/**
 * Builds the `transaction_audit_log` row of a [TransactionAuditEntry]: a fresh transaction id, the shop-clock time
 * stamps, the JSON of the states and metadata, the changes summary. Pure apart from the clock and the random id; it
 * writes nothing. [TransactionAuditServiceImpl.logTransaction] appends what it builds in its own transaction, and a
 * caller whose row must commit with its own writes appends it through `AuditWriteRepository.insertTransactionAudit`
 * inside that caller's transaction. The one place the row is spelled.
 */
object TransactionAuditRows {
    /** The row of [entry]; [json] encodes the states and the metadata. */
    fun build(
        entry: TransactionAuditEntry,
        json: Json = Json,
    ): NewTransactionAudit {
        with(entry) {
            // Generate unique transaction ID
            val transactionId = "TXN-${UUID.randomUUID()}"

            // The shop's wall time, exactly as ExceptionConverter stamps the rows it audits. NOT
            // Clock.System.now(): that is a UTC instant, and this column is compared, ordered and
            // date-filtered as a plain string against rows written in local time, so a UTC row sorted
            // and filtered as if its UTC wall time were local, and the audit-log screen — which only
            // truncates the string — displayed it that way too (E2E-2026-09-22 R3-5).
            val timestamp = currentTimeStamp().toString()

            // Serialize states to JSON
            val beforeStateJson = beforeState?.let { serializeToJson(it, json) }
            val afterStateJson = afterState?.let { serializeToJson(it, json) }
            // `json.encodeToString(it)` on a `Map<String, Any>` resolved a serializer for `Any` and threw
            // `SerializationException: Serializer for class 'Any' is not found` — for EVERY non-null
            // metadata map, including an empty one, because resolution happens before encoding. Three
            // call sites across two methods pass metadata, and each wraps this call in a catch-and-log,
            // so the exception was swallowed and the ROW WAS NEVER WRITTEN: `TSE_QUEUE_SIGNED`,
            // `TSE_POSSIBLE_DOUBLE_SIGN` and
            // `TSE_QUEUE_CANCELLED` all silently produced nothing. The M8 row recording that an operator
            // abandoned a Vorgang's Nachsignierung — a permanently unsigned Beleg under §146a AO — was
            // the most consequential casualty. Its own test never saw it: it asserts against a recording
            // fake, which never serializes.
            //
            // Values are stringified rather than the parameter being narrowed to `Map<String, String>`
            // because stringifying is TOTAL: it cannot throw, which is the right shape for a bug whose
            // whole damage came from an exception being swallowed. Narrowing would change implementors
            // rather than callers, and this change already edits the test fakes, so that was not the
            // reason either way.
            val metadataJson = metadata?.let { entries -> json.encodeToString(entries.mapValues { (_, value) -> value.toString() }) }

            // Generate changes summary if both states provided
            val changesSummary = generateChangesSummary(beforeState, afterState, operation, entityName)

            val createdAt = currentTimeStamp().toString()
            // Same clock as `timestamp` — a row whose two time columns disagree is harder to spot than one
            // that is wrong in both (E2E-2026-09-22 R3-5).
            return NewTransactionAudit(
                transactionId = transactionId,
                employeeId = employeeId,
                employeeNumber = employeeNumber,
                authorizationType = authorizationType,
                authorizingManagerId = authorizingManagerId,
                authorizingManagerName = null,
                operation = operation,
                entityType = entityType,
                entityId = entityId,
                entityName = entityName,
                beforeState = beforeStateJson,
                afterState = afterStateJson,
                changesSummary = changesSummary,
                deviceId = deviceId,
                ipAddress = ipAddress,
                reason = reason,
                // logTransaction takes no amount (follow-up 41); the column is written only by OperationAuditor.
                amountImpact = null,
                currencyCode = "EUR",
                metadata = metadataJson,
                timestamp = timestamp,
                fiscalRecordId = fiscalRecordId,
                traceId = traceId,
                createdAt = createdAt,
            )
        }
    }

    /**
     * Serialize any object to JSON string.
     * Handles various types safely.
     */
    private fun serializeToJson(
        obj: Any,
        json: Json,
    ): String =
        try {
            when (obj) {
                is String -> obj
                // The same defect the metadata encoding above had, and it NEVER once produced JSON:
                // `obj` smart-casts to `Map<*, *>`, kotlinx refuses star projections in type
                // arguments, and the throw landed in the catch below — so `before_state` and
                // `after_state` have always stored Kotlin map text (`{losingId=42, losingName=Acme}`)
                // rather than JSON. The live caller is `BusinessPartnerServiceImpl`'s merge row,
                // which passes a map for both states. Stringify the entries so a real
                // `Map<String, String>` serializer can be resolved.
                is Map<*, *> -> json.encodeToString(obj.entries.associate { (k, v) -> k.toString() to v.toString() })
                else -> json.encodeToString(obj.toString())
            }
        } catch (e: Exception) {
            // Last resort only. This used to run for EVERY map — a 100% failure rate the wording
            // "if serialization fails" concealed, because the output still looked plausible.
            obj.toString()
        }

    /**
     * Generate human-readable summary of changes.
     */
    private fun generateChangesSummary(
        beforeState: Any?,
        afterState: Any?,
        operation: String,
        entityName: String?,
    ): String? {
        if (beforeState == null && afterState == null) {
            return null
        }

        val entityDesc = entityName?.let { " for '$it'" } ?: ""
        return when {
            beforeState == null && afterState != null -> "Created$entityDesc"
            beforeState != null && afterState == null -> "Deleted$entityDesc"
            else -> "${operation.replace("_", " ").lowercase().replaceFirstChar { it.uppercase() }}$entityDesc"
        }
    }
}
