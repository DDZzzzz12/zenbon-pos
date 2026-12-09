package org.example.project.features.salesinvoice.domain.models

import kotlinx.datetime.LocalDateTime

/**
 * The TSE block a from-bill invoice froze from its bill's signature (`tse_*` columns), all null on a STANDALONE
 * invoice. [qrCodePayload] is written only for a NORMAL-mode signature and is the only place the ClientID survives.
 */
data class SalesInvoiceTseSnapshot(
    val serialNumber: String? = null,
    val transactionNumber: Long? = null,
    val signatureCounter: Long? = null,
    val signature: String? = null,
    val signatureAlgorithm: String? = null,
    val logTimeFormat: String? = null,
    val processType: String? = null,
    val startTime: LocalDateTime? = null,
    val endTime: LocalDateTime? = null,
    val timestamp: Long? = null,
    val startTimestamp: Long? = null,
    val qrCodePayload: String? = null,
)
