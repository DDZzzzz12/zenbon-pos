package org.example.project.features.document.domain.mapper

import org.example.project.features.document.domain.models.InvoiceAllowanceChargeRecord
import org.example.project.features.document.domain.models.InvoiceBookingRecord
import org.example.project.features.document.domain.models.InvoiceLineRecord
import org.example.project.features.document.domain.models.InvoiceRecord
import org.example.project.features.document.domain.models.InvoiceVatBreakdownRecord

/**
 * One invoice with everything its DTOs show, loaded for a whole batch by `InvoiceAggregateLoader`. It has
 * **no defaults**: a call site cannot silently drop the booking or the Storno.
 *
 * The three child lists are in id order.
 *
 * @property booking the booking decision, null when none was recorded.
 * @property storno the Storno the invoice takes part in, null for a live invoice.
 */
data class InvoiceAggregate(
    val invoice: InvoiceRecord,
    val lines: List<InvoiceLineRecord>,
    val vatBreakdown: List<InvoiceVatBreakdownRecord>,
    val allowancesCharges: List<InvoiceAllowanceChargeRecord>,
    val booking: InvoiceBookingRecord?,
    val storno: InvoiceStornoPair?,
)
