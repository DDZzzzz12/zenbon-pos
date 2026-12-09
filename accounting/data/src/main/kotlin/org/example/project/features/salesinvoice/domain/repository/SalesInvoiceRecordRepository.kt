package org.example.project.features.salesinvoice.domain.repository

import kotlinx.datetime.LocalDateTime
import org.example.project.features.salesinvoice.domain.models.NewSalesInvoice
import org.example.project.features.salesinvoice.domain.models.SalesInvoiceAggregate
import org.example.project.features.salesinvoice.domain.models.SalesInvoiceIssueSettlement
import org.example.project.features.salesinvoice.domain.models.SalesInvoiceListFilter
import org.example.project.features.salesinvoice.domain.models.SalesInvoiceRecord
import org.example.project.features.salesinvoice.domain.service.StandaloneInvoiceContent
import java.math.BigDecimal
import java.util.UUID

/**
 * `sales_invoice` and its four child tables as records, on any engine. Every method runs on the caller's
 * transaction and never opens one. It is the only repository of these tables.
 *
 * The draft mutators and [markIssued] are **compare-and-set** on `status = 'DRAFT'`, [markCancelled] on
 * `status = 'ISSUED'`: they return false (and write nothing) for a row that is missing or no longer in that status, so a
 * caller that read the status and lost a race cannot edit, renumber or re-cancel the invoice. On PostgreSQL READ
 * COMMITTED the `WHERE` is re-evaluated against the row the winner committed, which is what closes the concurrent issue
 * of one draft without a row lock.
 */
interface SalesInvoiceRecordRepository {
    /**
     * Inserts a `DRAFT` invoice and its children in list order and returns the stored header. A second live
     * invoice for one bill violates `sales_invoice_one_live_per_bill` (`ONE_LIVE_PER_BILL_KEY`) and fails the
     * caller's transaction.
     */
    fun createDraft(invoice: NewSalesInvoice): SalesInvoiceRecord

    fun findById(id: Long): SalesInvoiceRecord?

    /** The existing invoices among [ids], by id, chunked at 500. */
    fun findByIds(ids: Collection<Long>): Map<Long, SalesInvoiceRecord>

    /**
     * Writes the residual `open_amount` = [openAmount] (null clears it), nothing else; `AllocationWriter` calls it
     * with the residual it recomputed from the surviving allocations.
     */
    fun setOpenAmount(
        id: Long,
        openAmount: BigDecimal?,
    )

    /** The invoice with its children (id order), booking, preceding invoice and debtor; null when it does not exist. */
    fun loadAggregate(id: Long): SalesInvoiceAggregate?

    /** The bill's invoice that is not `CANCELLED` (the partial unique index allows one; lowest id if ever more). */
    fun liveForBill(billId: Long): SalesInvoiceRecord?

    /**
     * Whether [billId] has a non-cancelled invoice other than [excludingInvoiceId]. The issue-time re-check
     * excludes the invoice being issued, which is itself a live row for the bill.
     */
    fun hasLiveInvoiceForBill(
        billId: Long,
        excludingInvoiceId: Long? = null,
    ): Boolean

    /** Every existing invoice among [invoiceIds] mapped to its bill id (null for a standalone invoice), chunked at 500. */
    fun billLinksFor(invoiceIds: Collection<Long>): Map<Long, Long?>

    /**
     * Replaces a draft's whole content — header money, dates, terms, notes, lines (numbered from 1), VAT rows —
     * and deletes its allowances (a typed invoice has none). Buyer fields are trimmed, blank optionals stored as
     * NULL. False (nothing written) unless the invoice is still a `DRAFT`.
     */
    fun replaceDraftContent(
        id: Long,
        content: StandaloneInvoiceContent,
    ): Boolean

    /** Deletes a draft and (by cascade) its children; false unless the invoice is still a `DRAFT`. */
    fun deleteDraft(id: Long): Boolean

    /**
     * Writes the editor's booking values (trimmed, blank as NULL): updates the invoice's booking row when one
     * exists, else inserts one only when either raw value is non-null.
     */
    fun upsertBooking(
        invoiceId: Long,
        revenueAccountNo: String?,
        buCode: String?,
    )

    /** A page of [filter]'s invoices, ordered `issue_date DESC, id DESC`. */
    fun list(
        filter: SalesInvoiceListFilter,
        limit: Int,
        offset: Long,
    ): List<SalesInvoiceRecord>

    /** How many invoices [filter] matches (the total behind [list]). */
    fun count(filter: SalesInvoiceListFilter): Long

    /**
     * The DATEV AR scope: `STANDALONE` invoices that are `ISSUED` or `CANCELLED` with an issue date from [start] to
     * [end] (both included), ordered `invoice_number ASC, id ASC`.
     */
    fun standaloneBookedBetween(
        start: LocalDateTime,
        end: LocalDateTime,
    ): List<SalesInvoiceRecord>

    /**
     * Freezes a draft as `ISSUED` under [invoiceNumber], stamping [issuedBy] and the issue time; false (nothing
     * written) unless the invoice is still a `DRAFT`.
     */
    fun markIssued(
        id: Long,
        invoiceNumber: String,
        issuedBy: UUID?,
    ): Boolean

    /**
     * Marks an `ISSUED` invoice `CANCELLED`, stamping [cancelledBy], the time and the [reason] (trimmed, blank as
     * NULL); false (nothing written) unless the invoice is still `ISSUED`.
     */
    fun markCancelled(
        id: Long,
        cancelledBy: UUID?,
        reason: String?,
    ): Boolean

    /** Writes the issue-time [settlement] onto the invoice as given; unguarded, called after [markIssued] succeeded. */
    fun applyIssueSettlement(
        id: Long,
        settlement: SalesInvoiceIssueSettlement,
    )

    /** Points the invoice at its archived PDF ([documentId], a `documents` row). */
    fun linkDocument(
        id: Long,
        documentId: Long,
    )

    /** Inserts the invoice's booking row with the values as given (NULLs allowed); the invoice must have none yet. */
    fun insertBooking(
        invoiceId: Long,
        revenueAccountNo: String?,
        buCode: String?,
    )

    /** `ISSUED` invoices without an archived document — the invariant every issue and cancel must keep at zero. */
    fun countIssuedWithoutDocument(): Long
}
