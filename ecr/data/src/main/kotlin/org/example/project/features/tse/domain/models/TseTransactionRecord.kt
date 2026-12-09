package org.example.project.features.tse.domain.models

import kotlinx.datetime.LocalDateTime
import org.example.project.core.domain.enums.setup.TseMode

/**
 * One `tse_transaction` row as a record, for the readers outside fiscal: the bill, order and invoice TSE parts and
 * the receipt, QR and serial builders. Columns as [org.example.project.features.tse.database.tables.TseTransactionTable]
 * declares them; read [serialHex][org.example.project.utils.formatter.serialHex] rather than [tseSerialHex], so a row
 * written before V82 still resolves to hex.
 */
data class TseTransactionRecord(
    val id: Long,
    val tseSerialNumber: String?,
    val tseSerialHex: String?,
    val transactionNumber: Long?,
    val processType: String?,
    val processDataHash: String?,
    val signature: String?,
    val startTime: LocalDateTime?,
    val endTime: LocalDateTime?,
    val clientId: String?,
    val tseMode: TseMode,
    val referenceId: String?,
    val entityType: String?,
    val exportedFileReference: String?,
    val tseTimestamp: Long?,
    val tseStartTimestamp: Long?,
    val signatureCounter: Long?,
    val signatureAlgorithm: String?,
    val logTimeFormat: String?,
    val publicKey: String?,
    val certificate: String?,
    val state: TseTransactionState,
    val supersededById: Long?,
)
