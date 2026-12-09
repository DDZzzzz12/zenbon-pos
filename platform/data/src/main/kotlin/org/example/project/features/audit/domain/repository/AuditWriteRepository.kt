package org.example.project.features.audit.domain.repository

import org.example.project.features.audit.domain.models.NewEntryLog
import org.example.project.features.audit.domain.models.NewTransactionAudit

/**
 * The write side of the audit trail: appends change-feed (`entry_log`) and transaction-audit rows. Plain
 * data access: never opens a transaction, the caller runs it inside `Transactor.run`/`runIndependent`.
 * Text longer than its column is clipped, never rejected, so an overlong name cannot lose the row.
 */
interface AuditWriteRepository {
    /** Appends [row], stamped with the current shop time; returns the generated id. */
    fun insertEntryLog(row: NewEntryLog): Long

    /** Appends [row]; returns the generated id. */
    fun insertTransactionAudit(row: NewTransactionAudit): Long
}
