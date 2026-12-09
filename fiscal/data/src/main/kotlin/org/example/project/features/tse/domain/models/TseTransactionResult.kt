package org.example.project.features.tse.domain.models

import kotlinx.datetime.LocalDateTime

/**
 * What a device answer adds to a stored `tse_transaction` row. A null field keeps the stored value, so an update
 * that carries no end time (an `updateTransaction`) leaves the row's end time as it is.
 */
data class TseTransactionResult(
    val processDataHash: String? = null,
    val signature: String? = null,
    val endTime: LocalDateTime? = null,
    val exportedFileReference: String? = null,
    val tseTimestamp: Long? = null,
    val signatureCounter: Long? = null,
    val signatureAlgorithm: String? = null,
    val publicKey: String? = null,
    val certificate: String? = null,
    val state: TseTransactionState? = null,
)
