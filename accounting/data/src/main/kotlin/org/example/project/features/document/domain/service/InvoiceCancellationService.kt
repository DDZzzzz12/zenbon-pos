package org.example.project.features.document.domain.service

import org.example.project.core.domain.dto.document.DocumentDto

/**
 * Cancels an incoming invoice by a correction (Storno) instead of deleting its Beleg (T9-19).
 *
 * Nothing is removed: the original invoice and its document stay archived and visible, and a second
 * invoice row — the correction, the original's totals negated — neutralises it, so it no longer
 * counts as open in the supplier totals, the Rechnungen buckets, the Zuordnung suggestions or the
 * DATEV AP export. Throws `PosException`.
 *
 * The correction, its negated VAT rows and booking, and the settlement of both halves (residual zero,
 * review stamp) are written in **one** transaction: they commit together or not at all.
 */
interface InvoiceCancellationService {
    /**
     * Writes the correction for [invoiceId] and returns it.
     *
     * Refused with `INVOICE_NOT_CANCELLABLE` / 409 when the invoice is itself a
     * correction, is already cancelled, has no source document, shares its Beleg and invoice number with
     * another live invoice, or is allocated or marked paid (checked in that order). Audited as `CANCEL_INCOMING_INVOICE` on success
     * and on refusal alike.
     */
    suspend fun cancel(
        invoiceId: Long,
        request: DocumentDto.CancelInvoiceRequestDto,
        cancelledBy: String?,
    ): DocumentDto.InvoiceDto
}
