package org.example.project.testutils.seed.documents

import org.example.project.features.document.domain.models.InvoiceAllowanceChargeRecord
import org.example.project.features.document.domain.models.InvoiceBookingRecord
import org.example.project.features.document.domain.models.InvoiceLineRecord
import org.example.project.features.document.domain.models.InvoiceRecord
import org.example.project.features.document.domain.models.InvoiceVatBreakdownRecord

/**
 * An incoming invoice with its child rows, read in one transaction through `InvoiceRecordRepository` (step 5 S4f):
 * the record twin of the H2 fixture entity's `lines`, `vatBreakdown`, `allowancesCharges` and `booking` collections.
 * Child lists are in id order.
 */
data class LoadedInvoice(
    val record: InvoiceRecord,
    val lines: List<InvoiceLineRecord>,
    val vatBreakdown: List<InvoiceVatBreakdownRecord>,
    val allowancesCharges: List<InvoiceAllowanceChargeRecord>,
    val booking: InvoiceBookingRecord?,
)
