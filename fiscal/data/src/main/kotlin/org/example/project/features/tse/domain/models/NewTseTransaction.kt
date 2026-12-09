package org.example.project.features.tse.domain.models

import kotlinx.datetime.LocalDateTime
import org.example.project.core.domain.enums.setup.TseMode

/**
 * A `tse_transaction` row to insert: what the device answered when the transaction was started (NORMAL) or
 * quick-signed (SIMULATION), and the Vorgang it belongs to. The repository stores [tseSerialNumber] as hex in both
 * serial columns, except that a SIMULATION row has no hex serial (it names no device).
 */
data class NewTseTransaction(
    val tseSerialNumber: String?,
    val transactionNumber: Long,
    val processType: String?,
    val processDataHash: String?,
    val signature: String?,
    val startTime: LocalDateTime?,
    val clientId: String?,
    val tseMode: TseMode,
    /** The TSE's own StartTransaction log time (epoch seconds), distinct from [startTime] (the server clock). */
    val tseStartTimestamp: Long?,
    /** M7: the Vorgang this signature belongs to, so the TSE log is explainable per Vorgang. */
    val referenceId: String?,
    val entityType: String?,
    val state: TseTransactionState,
    /** TSE_ZEITFORMAT as last observed on the device; null until a status read has seen it. */
    val logTimeFormat: String?,
)
