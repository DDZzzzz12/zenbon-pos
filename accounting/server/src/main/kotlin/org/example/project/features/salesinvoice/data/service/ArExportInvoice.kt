package org.example.project.features.salesinvoice.data.service

import org.example.project.features.document.domain.models.DocumentRecord
import org.example.project.features.salesinvoice.domain.models.SalesInvoiceAggregate

/**
 * One invoice of the DATEV AR export as [ArExportSource] read it: the [aggregate] (VAT rows in id order, booking,
 * debtor) and its archived PDF's [sourceDocument] row, null when the invoice has no document or the row is gone.
 */
data class ArExportInvoice(
    val aggregate: SalesInvoiceAggregate,
    val sourceDocument: DocumentRecord?,
)
