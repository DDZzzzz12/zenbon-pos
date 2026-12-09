package org.example.project.features.document.data.service

import io.ktor.http.HttpStatusCode
import kotlinx.datetime.LocalDateTime
import org.example.project.core.domain.dto.document.DocumentDto
import org.example.project.core.error.PosErrorCode
import org.example.project.core.locks.AccountingLocks
import org.example.project.db.Transactor
import org.example.project.db.WriteLock
import org.example.project.features.document.data.repository.InvoiceStorno
import org.example.project.features.document.data.repository.InvoiceStornoRule
import org.example.project.features.document.domain.mapper.toDto
import org.example.project.features.document.domain.models.InvoiceBookingChange
import org.example.project.features.document.domain.models.InvoiceHeader
import org.example.project.features.document.domain.models.InvoiceRecord
import org.example.project.features.document.domain.repository.InvoiceRecordRepository
import org.example.project.features.document.domain.repository.VatBreakdownRow
import org.example.project.features.document.domain.service.InvoiceCancellationService
import org.example.project.infrastructure.errors.PosException
import org.example.project.utils.errorHandling.AuditSpec
import org.example.project.utils.errorHandling.OperationAuditor
import org.example.project.utils.formatter.currentTimeStamp
import org.example.project.utils.log.AuditEntityRef

/**
 * See [InvoiceCancellationService]. The incoming-invoice mirror of the outgoing side's
 * `SalesInvoiceServiceImpl.cancel`, which writes a `381` Gutschrift with negated totals and sets both
 * residuals to zero; this does the same with the columns the incoming model already has — the pair is
 * described in [InvoiceStorno], the rule in [InvoiceStornoRule].
 *
 * **One audited unit around one write transaction.** [auditor] writes the `CANCEL_INCOMING_INVOICE` row
 * (success or refusal); inside, one [tx] write transaction does every read and refusal first, then every
 * write, then maps the response — so the correction, its VAT rows and booking, and both settlements
 * commit together or not at all. Its first statement takes `AccountingLocks.ALLOCATION_LEDGER`: the "no
 * allocation" check and the zeroed residuals must not interleave with an allocation onto the same invoice,
 * which would otherwise pass its own status check against the not-yet-cancelled original.
 *
 * **Refused, not "handled", when the invoice is allocated or marked paid.** Money already went out
 * against it; cancelling it would leave the payment consumed by an invoice that no longer counts, and
 * the residual recompute on the next allocation change would resurrect it. The Zuordnung has to be
 * undone first (*Rückgängig*), which is an audited act of its own.
 */
class InvoiceCancellationServiceImpl(
    private val invoices: InvoiceRecordRepository,
    private val storno: InvoiceStornoResolver,
    private val aggregates: InvoiceAggregateLoader,
    private val auditor: OperationAuditor,
    private val tx: Transactor,
    private val writeLock: WriteLock,
) : InvoiceCancellationService {
    override suspend fun cancel(
        invoiceId: Long,
        request: DocumentDto.CancelInvoiceRequestDto,
        cancelledBy: String?,
    ): DocumentDto.InvoiceDto =
        auditor.audited(
            AuditSpec(
                context = "cancelIncomingInvoice(invoiceId=$invoiceId, cancelledBy=$cancelledBy)",
                employeeId = cancelledBy,
                operation = "CANCEL_INCOMING_INVOICE",
                entityType = "INVOICE",
                auditEntity = { correction -> auditEntityOf(invoiceId, correction) },
                // A refusal names the invoice too, not the "FAILED" placeholder.
                failedEntityId = invoiceId.toString(),
            ),
        ) {
            val reason = validatedReason(request)
            tx.run(write = true) {
                writeLock.lock(AccountingLocks.ALLOCATION_LEDGER)
                val original = invoices.findById(invoiceId) ?: throw notFound(invoiceId)
                requireCancellable(original)
                val correctionId = writeCorrection(original, reason, currentTimeStamp())
                val correction = checkNotNull(invoices.findById(correctionId)) { "Correction $correctionId vanished" }
                aggregates.load(listOf(correction)).getValue(correctionId).toDto()
            }
        }

    /**
     * Writes the correction for [original] and settles both halves; returns the correction's id. [now] is
     * the correction's issue date and both review stamps.
     */
    private fun writeCorrection(
        original: InvoiceRecord,
        reason: String,
        now: LocalDateTime,
    ): Long {
        val correction = invoices.create(original.sourceDocumentId, correctionHeader(original, now))
        // Same creditor, so the supplier's spend nets to zero across the pair.
        original.supplierId?.let { invoices.linkSupplierIfUnlinked(correction.id, it) }
        invoices.replaceVatBreakdown(correction.id, negatedVatRows(original))
        invoices.upsertBooking(correction.id, InvoiceBookingChange(bookingText = reason))

        // Both halves of the pair carry a zero residual: neither is an open item anywhere, and the
        // negative correction does not land in *Überzahlt* either. The correction is ours, written now —
        // there is nothing for a human to check, so it lands in *Fertig*; a cancelled original has nothing
        // left to check and the client cannot confirm a frozen invoice, so it must not stay in *Zu prüfen*
        // for ever. An earlier confirmation of the original is kept (the first one is the one an auditor
        // asks about).
        invoices.settleStornoHalf(correction.id, reviewedAt = now)
        invoices.settleStornoHalf(original.id, reviewedAt = now)
        return correction.id
    }

    /**
     * The correction's header, every field named: the original's seller identity and address and its
     * currency, the totals negated, BT-25 pointing at the original's number. Contact details, payment
     * terms, the buyer reference, the format and the due and delivery dates are the original's own
     * business and are not copied.
     */
    private fun correctionHeader(
        original: InvoiceRecord,
        now: LocalDateTime,
    ): InvoiceHeader {
        val header = original.header
        return InvoiceHeader(
            eInvoiceFormat = null,
            extractionSource = InvoiceStorno.EXTRACTION_SOURCE,
            invoiceNumber = null,
            issueDate = now,
            dueDate = null,
            deliveryDate = null,
            currency = header.currency,
            invoiceTypeCode = InvoiceStorno.TYPE_CODE,
            precedingInvoiceReference = header.invoiceNumber,
            buyerReference = null,
            sellerName = header.sellerName,
            sellerVatId = header.sellerVatId,
            sellerTaxNumber = header.sellerTaxNumber,
            sellerStreet = header.sellerStreet,
            sellerZip = header.sellerZip,
            sellerCity = header.sellerCity,
            sellerCountry = header.sellerCountry,
            sellerPhone = null,
            sellerEmail = null,
            paymentIban = null,
            paymentReference = null,
            paymentTermsText = null,
            lineNetTotal = header.lineNetTotal?.negate(),
            taxExclusiveTotal = header.taxExclusiveTotal?.negate(),
            taxTotal = header.taxTotal?.negate(),
            taxInclusiveTotal = header.taxInclusiveTotal?.negate(),
            amountDue = header.amountDue?.negate(),
        )
    }

    /** Fail fast, in the order an operator would want to hear about it. */
    private fun requireCancellable(original: InvoiceRecord) {
        val id = original.id
        val key = storno.keyOf(original)
        val candidates = storno.candidatesFor(listOf(original))
        if (InvoiceStornoRule.isCorrection(key)) {
            throw notCancellable("Invoice $id is itself a correction (Storno) and cannot be cancelled")
        }
        if (InvoiceStornoRule.correctionOf(key, candidates) != null) {
            throw notCancellable("Invoice $id is already cancelled")
        }
        if (original.sourceDocumentId == null) {
            throw notCancellable("Invoice $id has no Beleg; a correction is recorded against its Beleg")
        }
        // The link is (Beleg, invoice number); two invoices sharing both would make the correction
        // ambiguous, so the second one is refused rather than guessed at.
        if (InvoiceStornoRule.liveTwinCount(key, candidates) > 1) {
            throw notCancellable(
                "Invoice $id shares its Beleg and invoice number with another invoice; " +
                    "give it its own invoice number before cancelling it",
            )
        }
        if (invoices.hasAllocations(id)) {
            throw notCancellable("Invoice $id is allocated to a payment; undo the Zuordnung before cancelling it")
        }
        if (invoices.bookingsFor(listOf(id))[id]?.paidAt != null) {
            throw notCancellable("Invoice $id is marked paid; clear the payment date before cancelling it")
        }
    }

    /** The original's VAT rows in id order, amounts negated; the DATEV booking-text override is not copied. */
    private fun negatedVatRows(original: InvoiceRecord): List<VatBreakdownRow> =
        invoices.vatBreakdownFor(listOf(original.id))[original.id].orEmpty().map { row ->
            VatBreakdownRow(
                vatCategoryCode = row.vatCategoryCode,
                vatRate = row.vatRate,
                taxableAmount = row.taxableAmount.negate(),
                vatAmount = row.vatAmount.negate(),
                exemptionReasonCode = row.exemptionReasonCode,
                exemptionReasonText = row.exemptionReasonText,
            )
        }

    private fun validatedReason(request: DocumentDto.CancelInvoiceRequestDto): String {
        try {
            request.validate()
        } catch (e: IllegalArgumentException) {
            throw PosException(PosErrorCode.VALIDATION_FAILED, HttpStatusCode.BadRequest, e.message ?: "Invalid request")
        }
        return request.reason.trim()
    }

    /** The entity is the ORIGINAL — the invoice acted on — and the name carries the why. */
    private fun auditEntityOf(
        invoiceId: Long,
        correction: DocumentDto.InvoiceDto,
    ): AuditEntityRef =
        AuditEntityRef(
            id = invoiceId.toString(),
            name =
                "Invoice ${correction.precedingInvoiceReference ?: invoiceId} cancelled by correction " +
                    "${correction.id}: ${correction.booking?.bookingText.orEmpty()}",
        )

    private fun notFound(id: Long) = PosException(PosErrorCode.RESOURCE_NOT_FOUND, HttpStatusCode.NotFound, "Invoice with id=$id not found")

    private fun notCancellable(detail: String) = PosException(PosErrorCode.INVOICE_NOT_CANCELLABLE, HttpStatusCode.Conflict, detail)
}
