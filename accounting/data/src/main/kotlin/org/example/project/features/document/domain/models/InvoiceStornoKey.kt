package org.example.project.features.document.domain.models

/**
 * The five `invoice` columns that decide a Storno pairing: a correction is the row with
 * `extraction_source = STORNO` on the same source document whose [precedingInvoiceReference] equals the
 * original's [invoiceNumber] (null-safe) and whose id is higher.
 */
data class InvoiceStornoKey(
    val id: Long,
    val sourceDocumentId: Long?,
    val extractionSource: String,
    val invoiceNumber: String?,
    val precedingInvoiceReference: String?,
)
