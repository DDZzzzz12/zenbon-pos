package org.example.project.features.document.domain.models

import kotlinx.datetime.LocalDateTime
import java.math.BigDecimal

/**
 * The supplier-asserted and provenance columns of one `invoice` row: the 27 fields `InvoiceRecordRepository`
 * writes on create and replaces in full on update. Nothing in it is a booking decision (those are
 * `invoice_booking`, written through [InvoiceBookingChange]); identity (`source_document_id`), the creditor
 * link, the residual and the stamps are not here either.
 *
 * **No defaults, on purpose.** Both writes are full writes, nulls included, so a default would let an
 * omitted argument null a column silently: every create and update site names every field.
 *
 * [extractionSource] is `EINVOICE_XML`, `MANUAL` or `STORNO` (`OCR_LLM` survives on historical rows only).
 * [invoiceTypeCode] is BT-3 (UNTDID 1001), [precedingInvoiceReference] BT-25. Money is DECIMAL(19,4): it is
 * written rounded HALF_UP to scale 4 and read back at it.
 */
data class InvoiceHeader(
    val eInvoiceFormat: String?,
    val extractionSource: String,
    val invoiceNumber: String?,
    val issueDate: LocalDateTime?,
    val dueDate: LocalDateTime?,
    val deliveryDate: LocalDateTime?,
    val currency: String,
    val invoiceTypeCode: String,
    val precedingInvoiceReference: String?,
    val buyerReference: String?,
    val sellerName: String?,
    val sellerVatId: String?,
    val sellerTaxNumber: String?,
    val sellerStreet: String?,
    val sellerZip: String?,
    val sellerCity: String?,
    val sellerCountry: String?,
    val sellerPhone: String?,
    val sellerEmail: String?,
    val paymentIban: String?,
    val paymentReference: String?,
    val paymentTermsText: String?,
    val lineNetTotal: BigDecimal?,
    val taxExclusiveTotal: BigDecimal?,
    val taxTotal: BigDecimal?,
    val taxInclusiveTotal: BigDecimal?,
    val amountDue: BigDecimal?,
)
