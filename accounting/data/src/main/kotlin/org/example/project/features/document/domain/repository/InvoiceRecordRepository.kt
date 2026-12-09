package org.example.project.features.document.domain.repository

import kotlinx.datetime.LocalDateTime
import org.example.project.features.document.domain.models.InvoiceAllowanceChargeRecord
import org.example.project.features.document.domain.models.InvoiceBookingChange
import org.example.project.features.document.domain.models.InvoiceBookingRecord
import org.example.project.features.document.domain.models.InvoiceHeader
import org.example.project.features.document.domain.models.InvoiceLineRecord
import org.example.project.features.document.domain.models.InvoiceRecord
import org.example.project.features.document.domain.models.InvoiceStornoKey
import org.example.project.features.document.domain.models.InvoiceVatBreakdownRecord
import org.example.project.features.document.domain.models.UncapturedInvoiceDocument
import java.math.BigDecimal

/**
 * The normalized incoming-invoice aggregate (`invoice`, `invoice_line`, `invoice_vat_breakdown`,
 * `invoice_allowance_charge`, `invoice_booking`) on any `DatabaseEngine`, as records.
 *
 * It **never opens a transaction**: every call runs inside the caller's (`Transactor.run`).
 *
 * - **Supplier-asserted vs. booking.** The `invoice` header ([InvoiceHeader]) and its three child sets are
 *   the supplier's assertion; `invoice_booking` holds our own bookkeeping decisions. [upsertBooking] never
 *   touches `invoice`, and no header or child write touches `invoice_booking`, so a re-parse cannot erase a
 *   booking and a booking edit cannot alter what the supplier sent.
 * - **Full writes vs. partial edit.** [create] and [updateHeader] write every header field, nulls included
 *   ([InvoiceHeader] has no defaults); the child replacements replace the whole set. [upsertBooking] is the
 *   partial edit: a null in [InvoiceBookingChange] leaves the stored value, the named clear fields are nulled
 *   after the values (clearing wins).
 * - **Stamps.** `created_at` and `updated_at` come from the implementation's injected clock. [updateHeader]
 *   and the three child replacements stamp `updated_at`; [settleStornoHalf] does too. [upsertBooking],
 *   [linkSupplierIfUnlinked] and [markReviewed] do not.
 * - **Batch reads** return a map keyed by the requested id. An id **absent** from the map has no such row:
 *   no invoice ([findByIds]), no child row ([linesFor], [vatBreakdownFor], [allowancesChargesFor]), no
 *   booking ([bookingsFor]) or no invoice on that document ([firstBySourceDocuments]; an invoice without a
 *   document is under no key). Child lists are in id order, which is the order they were written in. `IN`
 *   lists are chunked at 500 ids.
 * - **Write rows** are [VatBreakdownRow], [InvoiceLineRow] and [AllowanceChargeRow], top-level types shared
 *   with the test fixtures (`LegacyDocumentFixtures`), so a second copy cannot drift.
 */
interface InvoiceRecordRepository {
    /**
     * Inserts an invoice sourced from [sourceDocumentId] (null for a bare XRechnung) and returns the stored row.
     * An unknown document is `NoSuchElementException("Document not found: …")`, not a foreign-key failure.
     */
    fun create(
        sourceDocumentId: Long?,
        header: InvoiceHeader,
    ): InvoiceRecord

    /** Replaces every header field, nulls included, and stamps `updated_at`. False when there is no such invoice. */
    fun updateHeader(
        id: Long,
        header: InvoiceHeader,
    ): Boolean

    /**
     * The three child replacements: delete the invoice's whole set, insert [rows] in order, stamp `updated_at`
     * (an empty list clears). An unknown invoice is `NoSuchElementException("Invoice not found: …")`.
     */
    fun replaceVatBreakdown(
        id: Long,
        rows: List<VatBreakdownRow>,
    )

    /** See [replaceVatBreakdown]. A duplicate `lineId` in [rows] violates `idx_invoice_line_invoice_id_line_id`. */
    fun replaceLines(
        id: Long,
        rows: List<InvoiceLineRow>,
    )

    /** See [replaceVatBreakdown]. */
    fun replaceAllowancesCharges(
        id: Long,
        rows: List<AllowanceChargeRow>,
    )

    /**
     * Creates the booking row if absent, updates it if present, with [InvoiceBookingChange.applyTo]'s values;
     * returns the stored row. Never touches `invoice`. An unknown invoice is
     * `NoSuchElementException("Invoice not found: …")`. Two concurrent first writes for one invoice: the second
     * insert violates `idx_invoice_booking_invoice_id` and its transaction fails.
     */
    fun upsertBooking(
        id: Long,
        change: InvoiceBookingChange,
    ): InvoiceBookingRecord

    /** Links [supplierId] only when the invoice has no creditor yet; does not stamp `updated_at`. True when linked now. */
    fun linkSupplierIfUnlinked(
        id: Long,
        supplierId: Long,
    ): Boolean

    /** Stamps `reviewed_at` only when it is null (the first stamp wins); does not stamp `updated_at`. True when stamped now. */
    fun markReviewed(
        id: Long,
        at: LocalDateTime,
    ): Boolean

    /**
     * Settles one half of a Storno pair: `open_amount = 0`, `reviewed_at` set to [reviewedAt] only when null,
     * `updated_at` stamped. An unknown invoice is `NoSuchElementException("Invoice not found: …")`.
     */
    fun settleStornoHalf(
        id: Long,
        reviewedAt: LocalDateTime,
    )

    /**
     * Writes the allocation residual `open_amount` = [openAmount] (null clears it), nothing else. Only
     * `AllocationWriter` calls it, with the residual it recomputed from the surviving allocations.
     */
    fun setOpenAmount(
        id: Long,
        openAmount: BigDecimal?,
    )

    fun findById(id: Long): InvoiceRecord?

    fun findByIds(ids: Collection<Long>): Map<Long, InvoiceRecord>

    /** Every invoice, in id order. */
    fun findAll(): List<InvoiceRecord>

    /** The earliest invoice by id on [documentId] (one scan may carry several); null when there is none. */
    fun firstBySourceDocument(documentId: Long): InvoiceRecord?

    /** [firstBySourceDocument] for many documents, in a fixed number of queries; absent = no invoice. */
    fun firstBySourceDocuments(documentIds: Collection<Long>): Map<Long, InvoiceRecord>

    fun linesFor(ids: Collection<Long>): Map<Long, List<InvoiceLineRecord>>

    fun vatBreakdownFor(ids: Collection<Long>): Map<Long, List<InvoiceVatBreakdownRecord>>

    fun allowancesChargesFor(ids: Collection<Long>): Map<Long, List<InvoiceAllowanceChargeRecord>>

    fun bookingsFor(ids: Collection<Long>): Map<Long, InvoiceBookingRecord>

    /** The Storno key of every invoice on [documentIds], in id order. */
    fun stornoKeysOnDocuments(documentIds: Collection<Long>): List<InvoiceStornoKey>

    /** Whether any `payment_allocation` row, of any source, points at the invoice. */
    fun hasAllocations(id: Long): Boolean

    /**
     * Invoices by review state ([reviewed] null = both), `issue_date DESC` with a missing issue date last,
     * ties by `id DESC`, paged.
     */
    fun byReviewState(
        reviewed: Boolean?,
        limit: Int,
        offset: Long,
    ): List<InvoiceRecord>

    fun countByReviewState(reviewed: Boolean?): Long

    /** Active `INVOICE` documents without an invoice row, `uploaded_at DESC, id DESC`, paged. */
    fun uncapturedDocuments(
        limit: Int,
        offset: Long,
    ): List<UncapturedInvoiceDocument>

    fun countUncapturedDocuments(): Long

    /**
     * The DATEV AP export scope: invoices issued in `[from, to]` (both bounds included) whose Beleg is active
     * or that have none, in id order.
     */
    fun issuedBetween(
        from: LocalDateTime,
        to: LocalDateTime,
    ): List<InvoiceRecord>
}
