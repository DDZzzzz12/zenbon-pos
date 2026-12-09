package org.example.project.features.allocation.domain.service

import org.example.project.money.Decimal

/**
 * The one spelling of "still open" for incoming and outgoing invoices.
 *
 * Why the fallbacks exist: `open_amount` is not written on insert. It stays NULL until the allocation writer first
 * allocates a payment, which for an invoice from the e-invoice pipeline means until it is paid, so a bare
 * `open_amount > 0` shows a party who owes thousands as owing €0. That already happened once: the Rechnungen queue
 * showed Metro AG at €4.819,50 open while the Lieferanten list beside it showed €0,00. `amount_due` (BT-115) and then
 * the gross are therefore the fallbacks, and a stated zero, unlike a NULL, closes the invoice.
 *
 * The SQL fragments are the canonical text every shared query writes (the `COALESCE(open, due, gross) > 0` form,
 * equivalent to the explicit NULL cascade: `COALESCE` stops at the first non-NULL term, a settled zero included;
 * `+ 0.0` makes SQLite compare the TEXT column as a number). `ResidualPredicateSpellingTest` fails on any `.sq`
 * text that starts the cascade and is not exactly one of them. The Kotlin twins reduce detail rows read with the
 * same predicate.
 */
object OpenResidual {
    /** An incoming invoice is open while its residual is positive and its booking is unpaid. */
    const val INVOICE_OPEN_SQL =
        "(COALESCE(invoice.open_amount, invoice.amount_due, invoice.tax_inclusive_total) + 0.0) > 0 " +
            "AND invoice_booking.paid_at IS NULL"

    /** An outgoing invoice is open while its residual is positive and it is `ISSUED`. */
    const val SALES_INVOICE_OPEN_SQL =
        "(COALESCE(sales_invoice.open_amount, sales_invoice.amount_due, sales_invoice.tax_inclusive_total) + 0.0) > 0 " +
            "AND sales_invoice.status = 'ISSUED'"

    /** What an incoming invoice still owes: the first set of open, due and gross, kept only when positive. */
    fun invoiceOpen(
        open: Decimal?,
        due: Decimal?,
        gross: Decimal?,
    ): Decimal? = firstPositive(open, due, gross)

    /** What an outgoing invoice still owes; the same cascade as [invoiceOpen] (the status test is the caller's). */
    fun salesInvoiceOpen(
        open: Decimal?,
        due: Decimal?,
        gross: Decimal?,
    ): Decimal? = firstPositive(open, due, gross)

    private fun firstPositive(
        open: Decimal?,
        due: Decimal?,
        gross: Decimal?,
    ): Decimal? = (open ?: due ?: gross)?.takeIf { it.signum > 0 }
}
