package org.example.project.features.kassenbuch.data.service

import org.example.project.features.document.domain.models.DocumentRecord
import org.example.project.features.document.domain.models.InvoiceBookingRecord
import org.example.project.features.document.domain.models.InvoiceRecord
import org.example.project.features.document.domain.models.InvoiceVatBreakdownRecord

/**
 * One invoice of the DATEV AP export as [DatevApInvoiceSource.snapshot] read it: immutable, so the mapping and
 * the PDF reads run after the transaction committed.
 *
 * [vatBreakdown] is in `invoice_vat_breakdown.id` order (one ledger entry per row). [booking] is null when the
 * invoice has no `invoice_booking` row. [sourceDocument] is the Beleg whose stored file is attached, null for a
 * bare XRechnung without one.
 */
data class DatevApInvoice(
    val invoice: InvoiceRecord,
    val booking: InvoiceBookingRecord?,
    val vatBreakdown: List<InvoiceVatBreakdownRecord>,
    val sourceDocument: DocumentRecord?,
)
