package org.example.project.features.salesinvoice.domain.models

import org.example.project.features.debtor.domain.models.DebtorRecord

/**
 * One invoice with everything its wire shape, PDF and e-invoice read: the [header], its children in id order (the
 * order they were written in; the mapper, PDF and e-invoice sort lines by `lineNo` and allowances by `position`),
 * the one [booking] row if any, the [preceding] invoice a 381 reverses (loaded explicitly, not lazily) and the
 * [debtor] with its party.
 */
data class SalesInvoiceAggregate(
    val header: SalesInvoiceRecord,
    val lines: List<SalesInvoiceLineRecord>,
    val vatBreakdown: List<SalesInvoiceVatBreakdownRecord>,
    val allowances: List<SalesInvoiceAllowanceChargeRecord>,
    val booking: SalesInvoiceBookingRecord?,
    val preceding: SalesInvoiceRecord?,
    val debtor: DebtorRecord?,
)
