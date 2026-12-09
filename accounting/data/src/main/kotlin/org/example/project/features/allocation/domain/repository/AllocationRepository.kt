package org.example.project.features.allocation.domain.repository

import org.example.project.features.allocation.domain.models.AllocationTargetLabels
import org.example.project.features.allocation.domain.models.NewAllocation
import org.example.project.features.allocation.domain.models.PaymentAllocationRecord
import java.math.BigDecimal

/**
 * Plain data access over `payment_allocation`, returning records.
 *
 * The repository **never opens a transaction**: an allocation and the two residuals it changes have to be
 * one atomic write. Pairing the write with the residuals is `AllocationWriter`'s job, not this interface's;
 * nothing else should call [create] or [delete] directly.
 *
 * The `allocatedAmountsFor…` methods return the individual amounts (in allocation id order) rather than a
 * SQL `SUM`, so the residual is computed by the one pure formula every reading shares.
 */
interface AllocationRepository {
    /** Stamps `created_at` and returns the stored row. */
    fun create(allocation: NewAllocation): PaymentAllocationRecord

    fun findById(id: Long): PaymentAllocationRecord?

    /** Every allocation made from any of [transactionIds], grouped by transaction, each list in id order. */
    fun byBankTransactions(transactionIds: Collection<Long>): Map<Long, List<PaymentAllocationRecord>>

    /** The target labels of each allocation in [allocationIds]; an unknown id has no key. */
    fun labelsFor(allocationIds: Collection<Long>): Map<Long, AllocationTargetLabels>

    /**
     * How many allocations carry each `matched_by`, as one grouped query rather than a scan.
     *
     * Only the values actually present come back — filling in the constants nothing has used is the
     * service's job, because *which* constants exist is a domain question and not this table's.
     */
    fun countByMatchedBy(): Map<String, Long>

    /** The same, for `matched_signal`; rows with none — every manual assignment — are excluded. */
    fun countByMatchedSignal(): Map<String, Long>

    /** False when nothing had that id. */
    fun delete(id: Long): Boolean

    fun allocatedAmountsForBankTransaction(transactionId: Long): List<BigDecimal>

    fun allocatedAmountsForInvoice(invoiceId: Long): List<BigDecimal>

    /** The AR mirror of [allocatedAmountsForInvoice], for a `SALES_INVOICE` target. */
    fun allocatedAmountsForSalesInvoice(salesInvoiceId: Long): List<BigDecimal>

    fun allocatedAmountsForInstalment(instalmentId: Long): List<BigDecimal>

    /**
     * How many bank transactions are allocated to each document's invoice, for many documents in a fixed number
     * of queries (never one per document); absent from the map means 0. The document list's allocation badge.
     *
     * Incoming invoice: rows whose `invoice_id` is the document's **earliest invoice by id** (as
     * `InvoiceRecordRepository.firstBySourceDocuments` resolves it); outgoing invoice: the same over
     * `sales_invoice_id` for the document's earliest sales invoice by id. Both count **distinct**
     * `bank_transaction_id` and only bank-transaction sources; a document carrying both gets the sum. A reversed
     * allocation has no row left (the Stornolauf and *Rückgängig* delete it), so reversals need no filter. An
     * empty [documentIds] touches no table.
     */
    fun bankTransactionCountsByDocuments(documentIds: Collection<Long>): Map<Long, Int>

    /** True when a `bill` row (the till receipt of a `TILL_RECEIPT` source) has that id. */
    fun billExists(id: Long): Boolean

    /** True when a `kassenbuch_header` row (a cash-book source or a Geldtransit's other half) has that id. */
    fun kassenbuchEntryExists(id: Long): Boolean
}
