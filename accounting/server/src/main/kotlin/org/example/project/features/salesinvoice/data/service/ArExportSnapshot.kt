package org.example.project.features.salesinvoice.data.service

/**
 * Everything the DATEV AR export needs from the database, read in one transaction by [ArExportSource.snapshot]:
 * the default shop's name (the XML `clientName`) and the in-scope invoices in `invoice_number` order. Immutable;
 * holds no entity and no open cursor.
 */
data class ArExportSnapshot(
    val shopName: String,
    val invoices: List<ArExportInvoice>,
)
