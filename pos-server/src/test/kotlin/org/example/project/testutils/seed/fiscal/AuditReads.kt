package org.example.project.testutils.seed.fiscal

import org.example.project.testutils.TransactionAuditRow
import org.example.project.testutils.seed.TestDbScope
import org.example.project.testutils.seed.decimalOrNull

/**
 * `testutils.TransactionAuditRows.all()` on a [TestDbScope]: every `transaction_audit_log` row by id, read with plain
 * SQL into the same [TransactionAuditRow] (step 5 S4d; the H2 version reads through the Exposed table object).
 */
fun TestDbScope.transactionAuditRows(): List<TransactionAuditRow> =
    sql.rows("SELECT * FROM transaction_audit_log ORDER BY id").map { r ->
        TransactionAuditRow(
            transactionId = r["transaction_id"] as String,
            employeeId = r["employee_id"] as String,
            employeeNumber = r["employee_number"] as String,
            authorizationType = r["authorization_type"] as String,
            authorizingManagerId = r["authorizing_manager_id"] as String?,
            authorizingManagerName = r["authorizing_manager_name"] as String?,
            operation = r["operation"] as String,
            entityType = r["entity_type"] as String,
            entityId = r["entity_id"] as String,
            entityName = r["entity_name"] as String?,
            beforeState = r["before_state"] as String?,
            afterState = r["after_state"] as String?,
            changesSummary = r["changes_summary"] as String?,
            deviceId = r["device_id"] as String?,
            ipAddress = r["ip_address"] as String?,
            reason = r["reason"] as String?,
            amountImpact = r.decimalOrNull("amount_impact"),
            currencyCode = r["currency_code"] as String,
            metadata = r["metadata"] as String?,
            timestamp = r["timestamp"] as String,
            fiscalRecordId = r["fiscal_record_id"] as String?,
            traceId = r["trace_id"] as String?,
            createdAt = r["created_at"] as String,
        )
    }
