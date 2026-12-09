package org.example.project.features.document.data.service

import kotlinx.datetime.LocalDate
import kotlinx.datetime.LocalDateTime
import kotlinx.datetime.atTime
import org.example.project.einvoice.model.EInvoice
import org.example.project.einvoice.model.EInvoiceAllowanceCharge
import org.example.project.einvoice.model.EInvoiceFormat
import org.example.project.einvoice.model.EInvoiceLine
import org.example.project.einvoice.model.EInvoiceVatBreakdown
import org.example.project.features.document.domain.models.InvoiceHeader
import org.example.project.features.document.domain.repository.AllowanceChargeRow
import org.example.project.features.document.domain.repository.InvoiceLineRow
import org.example.project.features.document.domain.repository.InvoiceRecordRepository
import org.example.project.features.document.domain.repository.VatBreakdownRow
import org.example.project.features.supplier.data.service.InvoiceSupplierAssignment
import org.example.project.features.supplier.data.service.SupplierResolution
import org.slf4j.LoggerFactory

/**
 * Writes a parsed [EInvoice] into the normalized invoice model — the bridge between the
 * format-agnostic `:accounting-einvoice` parser and this project's persistence.
 *
 * The dependency runs one way only: this module may use `:accounting-einvoice`, never the reverse. The class
 * takes a repository, an assignment and a model and nothing else — no Ktor, no Koin — so it can be
 * exercised directly from a test. It opens no transaction: each call runs inside the caller's `tx.run`.
 *
 * ### Two steps, two transactions
 * [write] stores the invoice; [linkSupplier] resolves and links its creditor. The caller runs them in
 * **separate** transactions, the link after the invoice has committed, so a creditor resolution failure
 * (on PostgreSQL a failed statement aborts its transaction) can cost the link but never the invoice.
 *
 * ### Provenance
 * Everything written here is marked `extraction_source = EINVOICE_XML`. That is not decoration: it
 * records that the data came from a structured payload the supplier signed off on, rather than
 * from an OCR guess or an operator's typing, and the editor treats such an invoice as read-only on
 * exactly that basis. `e_invoice_format` records *which* payload.
 *
 * ### Re-parsing replaces, it does not duplicate
 * Keyed on [InvoiceRecordRepository.firstBySourceDocument]: an invoice already extracted from the
 * same source document is updated in place and its child rows replaced, matching the discipline
 * the legacy backfill uses. `source_document_id` is a plain index, not unique, so without this
 * check a second parse of one upload would leave two invoices behind and every downstream
 * consumer — document search, the DATEV AP export — would count the amount twice.
 *
 * An invoice with no source document (`sourceDocumentId == null`, a bare XRechnung XML) has no key
 * to match on and is always created.
 *
 * ### Full replace of the header, never the booking
 * The update leg goes through [InvoiceRecordRepository.updateHeader], which replaces every
 * supplier-asserted field including the nulls. That is correct here — the parse result is a
 * complete picture of the invoice — and it means a term that disappeared from the re-issued XML is
 * cleared rather than left stale. The booking is **never** written: it lives on a separate table
 * precisely so a re-parse cannot erase an operator's bookkeeping decision.
 */
class ParsedInvoiceWriter(
    private val invoices: InvoiceRecordRepository,
    private val supplierAssignment: InvoiceSupplierAssignment,
) {
    private val logger = LoggerFactory.getLogger(ParsedInvoiceWriter::class.java)

    companion object {
        /**
         * The `InvoiceTable.extractionSource` value marking data as coming from structured XML.
         *
         * `internal` rather than private because `LegacyInvoiceSync` must recognise it to know which
         * invoices it may not overwrite. One home for the literal: a second copy that drifted would
         * silently disable that guard, and no test would fail.
         */
        internal const val EXTRACTION_SOURCE = "EINVOICE_XML"

        /**
         * UNTDID 1001 `380`, commercial invoice — the column's own default, restated here because
         * `EInvoice.invoiceTypeCode` is nullable (a sender may state nothing) while the column is
         * `NOT NULL`. A document that states no type is an ordinary invoice.
         */
        private const val DEFAULT_INVOICE_TYPE_CODE = "380"
    }

    /**
     * Persists [invoice] — the header (created, or replaced in full) and its three child sets — linked to
     * [sourceDocumentId] when the payload arrived inside a stored file. Returns the invoice id, whether it
     * was created or replaced. Writes no booking and links no creditor (see [linkSupplier]).
     */
    fun write(
        invoice: EInvoice,
        sourceDocumentId: Long?,
    ): Long {
        val header = headerOf(invoice)
        val existing = sourceDocumentId?.let { invoices.firstBySourceDocument(it) }
        val invoiceId =
            if (existing == null) {
                invoices.create(sourceDocumentId, header).id
            } else {
                // Provenance travels with the content: the row being replaced may be a MANUAL one an
                // operator typed; every field is about to come from the supplier's XML, so the label
                // follows, or `updateInvoiceSupplierContent`'s read-only guard stays off on parsed content.
                check(invoices.updateHeader(existing.id, header)) { "Invoice ${existing.id} vanished during re-parse" }
                existing.id
            }

        invoices.replaceVatBreakdown(invoiceId, invoice.vatBreakdown.map(::toVatRow))
        invoices.replaceLines(invoiceId, invoice.lines.map(::toLineRow))
        invoices.replaceAllowancesCharges(invoiceId, invoice.allowancesCharges.map(::toAllowanceChargeRow))
        return invoiceId
    }

    /**
     * Resolves and links the creditor of the stored invoice [invoiceId]; null when the invoice is gone.
     * Reports an IBAN the creditor has never used. Run it in its own transaction, after [write]'s committed.
     */
    fun linkSupplier(invoiceId: Long): SupplierResolution? {
        val invoice = invoices.findById(invoiceId) ?: return null
        val resolution = supplierAssignment.assign(invoice)
        reportUnknownIban(invoiceId, invoice.header.paymentIban, resolution)
        return resolution
    }

    /**
     * An invoice quoting an IBAN this creditor has never used is the payment-redirection pattern:
     * the supplier's name and VAT ID check out, only the bank account moved. The resolver registers
     * the IBAN regardless — suppliers do change banks, and refusing the invoice would be wrong — so
     * the log line is what survives the transaction.
     *
     * **Interim carrier of the signal.** The capture screen that shows this to an operator before
     * they pay is a later slice; until it lands, the WARN in the server log is the only place the
     * warning exists, so it is deliberately loud and carries every identifier needed to find the
     * document by hand.
     */
    private fun reportUnknownIban(
        invoiceId: Long,
        iban: String?,
        resolution: SupplierResolution,
    ) {
        if (!resolution.ibanWasUnknown) return
        logger.warn(
            "Invoice {} quotes IBAN {} for supplier {}, which that supplier has never used before — " +
                "verify the bank details over a known phone number before paying (payment-redirection risk).",
            invoiceId,
            iban,
            resolution.supplier?.id,
        )
    }

    /**
     * One header for both legs, every field named ([InvoiceHeader] has no defaults). `sourceDocumentId` is
     * identity rather than content and is written by the create leg only.
     */
    private fun headerOf(invoice: EInvoice): InvoiceHeader =
        InvoiceHeader(
            eInvoiceFormat = formatCode(invoice.format),
            extractionSource = EXTRACTION_SOURCE,
            invoiceNumber = invoice.invoiceNumber,
            issueDate = invoice.issueDate.atStartOfDay(),
            dueDate = invoice.dueDate?.atStartOfDay(),
            deliveryDate = invoice.deliveryDate?.atStartOfDay(),
            currency = invoice.currency,
            invoiceTypeCode = invoice.invoiceTypeCode ?: DEFAULT_INVOICE_TYPE_CODE,
            precedingInvoiceReference = invoice.precedingInvoiceReference,
            buyerReference = invoice.buyerReference,
            sellerName = invoice.seller.name.cutTo(255),
            sellerVatId = invoice.seller.vatId,
            sellerTaxNumber = invoice.seller.taxNumber,
            sellerStreet = invoice.seller.street.cutTo(255),
            sellerZip = invoice.seller.zip,
            sellerCity = invoice.seller.city.cutTo(100),
            sellerCountry = invoice.seller.country,
            sellerPhone = invoice.seller.phone.cutTo(50),
            sellerEmail = invoice.seller.email,
            paymentIban = invoice.paymentIban,
            paymentReference = invoice.paymentReference,
            paymentTermsText = invoice.paymentTermsText.cutTo(255),
            lineNetTotal = invoice.lineNetTotal,
            taxExclusiveTotal = invoice.taxExclusiveTotal,
            taxTotal = invoice.taxTotal,
            taxInclusiveTotal = invoice.taxInclusiveTotal,
            amountDue = invoice.amountDue,
        )

    /**
     * Cuts supplier free text to its column width: EN 16931 sets no limit, and one long value must not cost the
     * whole extraction (the original XML stays archived). Identifiers (numbers, VAT ID, IBAN, references, e-mail)
     * are never cut, because a shortened one is a different value. Never leaves half a surrogate pair behind.
     */
    @JvmName("cutToOrNull")
    private fun String?.cutTo(max: Int): String? = this?.cutTo(max)

    private fun String.cutTo(max: Int): String = if (length <= max) this else take(max).let { if (it.last().isHighSurrogate()) it.dropLast(1) else it }

    /**
     * The `e_invoice_format` column's declared domain is `zugferd | factur-x | xrechnung | ubl`,
     * which is the lowercased enum name with the underscore written as the hyphen the format's own
     * name carries. A plain `name.lowercase()` would store `factur_x` and fall outside that domain.
     */
    private fun formatCode(format: EInvoiceFormat): String = format.name.lowercase().replace('_', '-')

    /** The model carries dates as [LocalDate]; the columns are `datetime`, so midnight it is. */
    private fun LocalDate.atStartOfDay(): LocalDateTime = atTime(0, 0)

    private fun toVatRow(row: EInvoiceVatBreakdown) =
        VatBreakdownRow(
            vatCategoryCode = row.categoryCode,
            vatRate = row.rate,
            taxableAmount = row.taxableAmount,
            vatAmount = row.vatAmount,
            exemptionReasonCode = row.exemptionReasonCode,
            exemptionReasonText = row.exemptionReasonText.cutTo(500),
            // `description` is the per-line DATEV booking-text override, an internal bookkeeping
            // decision. An e-invoice has no such term, so it stays null rather than borrowing the
            // exemption text.
        )

    private fun toLineRow(line: EInvoiceLine) =
        InvoiceLineRow(
            lineId = line.lineId,
            itemName = line.itemName.cutTo(500),
            quantity = line.quantity,
            unitCode = line.unitCode,
            netUnitPrice = line.netUnitPrice,
            lineNetAmount = line.lineNetAmount,
            vatCategoryCode = line.vatCategoryCode,
            vatRate = line.vatRate,
            itemDescription = line.itemDescription,
            sellerItemId = line.sellerItemId,
            buyerItemId = line.buyerItemId,
            itemStandardId = line.itemStandardId,
        )

    private fun toAllowanceChargeRow(row: EInvoiceAllowanceCharge) =
        AllowanceChargeRow(
            isCharge = row.isCharge,
            amount = row.amount,
            vatCategoryCode = row.vatCategoryCode,
            vatRate = row.vatRate,
            baseAmount = row.baseAmount,
            percentage = row.percentage,
            reasonCode = row.reasonCode,
            reasonText = row.reasonText.cutTo(500),
        )
}
