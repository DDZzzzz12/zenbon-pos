package org.example.project.features.kassenbuch.data.service

/**
 * Everything the DATEV AP export needs from the database, read in one transaction by
 * [DatevApInvoiceSource.snapshot]: the default shop's name (the XML `clientName`) and the in-scope invoices in
 * `invoice.id` order. Immutable; holds no entity and no open cursor.
 */
data class DatevApSnapshot(
    val shopName: String,
    val invoices: List<DatevApInvoice>,
)
