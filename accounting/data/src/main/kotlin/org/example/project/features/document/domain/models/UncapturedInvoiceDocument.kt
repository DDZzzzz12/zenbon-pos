package org.example.project.features.document.domain.models

/** An active `INVOICE` document with no invoice row: one entry of the Rechnungen list's *Zu erfassen* bucket. */
data class UncapturedInvoiceDocument(
    val documentId: Long,
    val filename: String,
)
