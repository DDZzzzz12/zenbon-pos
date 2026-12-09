package org.example.project.features.allocation.data.service

import org.example.project.core.locks.AccountingLocks
import org.example.project.db.WriteLock
import org.example.project.features.allocation.domain.models.AllocationSourceKind
import org.example.project.features.allocation.domain.models.AllocationTargetKind
import org.example.project.features.allocation.domain.models.NewAllocation
import org.example.project.features.allocation.domain.models.PaymentAllocationRecord
import org.example.project.features.allocation.domain.repository.AllocationRepository
import org.example.project.features.contract.domain.repository.ContractRepository
import org.example.project.features.document.domain.repository.BankStatementRecordRepository
import org.example.project.features.document.domain.repository.InvoiceRecordRepository
import org.example.project.features.salesinvoice.domain.repository.SalesInvoiceRecordRepository

/**
 * The only supported way to add or remove an allocation.
 *
 * An allocation and the two residuals it changes are written **together or not at all**. A caller
 * able to write one without the other would drift, and a drifted residual is money reported wrong —
 * that pairing is the whole reason this class exists, and why nothing else should call
 * [AllocationRepository.create] or [AllocationRepository.delete].
 *
 * Both residuals are **recomputed** from the surviving allocation rows, never adjusted by a delta.
 * Delta arithmetic is faster and drifts the moment any other path touches a row; a recompute cannot.
 * The bases are read through the owning record repositories and the residual is written back with a plain
 * `UPDATE … SET open_amount` on each.
 *
 * **Runs in the caller's write transaction** and never opens its own, so the allocation and the residuals
 * commit as one. Each write takes [AccountingLocks.ALLOCATION_LEDGER] first: the recompute is a
 * read-modify-write, and two concurrent allocations on one target would otherwise each sum only their own
 * view and the later commit would overwrite the other's residual. The caller normally holds the key already
 * (it takes it before its own headroom and status checks); taking it again here is free
 * (`pg_advisory_xact_lock` is re-entrant within a transaction) and protects a caller that forgot.
 *
 * Nothing here writes to `kassenbuch_header`: those rows are TSE-signed and lockable, and a cash-book entry
 * is a *source*, read only.
 */
class AllocationWriter(
    private val repository: AllocationRepository,
    private val invoices: InvoiceRecordRepository,
    private val salesInvoices: SalesInvoiceRecordRepository,
    private val contracts: ContractRepository,
    private val statements: BankStatementRecordRepository,
    private val writeLock: WriteLock,
) {
    /** Writes [allocation], then recomputes the residual on each side that has one. */
    fun allocate(allocation: NewAllocation): PaymentAllocationRecord {
        requireSourceId(allocation)
        writeLock.lock(AccountingLocks.ALLOCATION_LEDGER)
        val written = repository.create(allocation)
        recomputeSourceResidual(allocation.sourceKind, allocation.bankTransactionId)
        recomputeTargetResidual(allocation.targetKind, allocation.invoiceId, allocation.contractInstalmentId, allocation.salesInvoiceId)
        return written
    }

    /**
     * Removes the allocation and restores both residuals. A no-op when [allocationId] matches
     * nothing — there is then nothing whose removal could have changed a residual.
     */
    fun remove(allocationId: Long) {
        writeLock.lock(AccountingLocks.ALLOCATION_LEDGER)
        // Read off the stored row, not a request: reversal is the only path that learns which
        // target a residual has to be restored on from the allocation itself.
        val existing = repository.findById(allocationId) ?: return

        repository.delete(allocationId)

        recomputeSourceResidual(AllocationSourceKind.valueOf(existing.sourceKind), existing.bankTransactionId)
        recomputeTargetResidual(
            AllocationTargetKind.valueOf(existing.targetKind),
            existing.invoiceId,
            existing.contractInstalmentId,
            existing.salesInvoiceId,
        )
    }

    /**
     * A cash-book source has no residual to keep: `kassenbuch_header` carries no `open_amount`, and
     * it is never written to anyway. The bank side is the only source with a queue behind it.
     */
    private fun recomputeSourceResidual(
        kind: AllocationSourceKind,
        bankTransactionId: Long?,
    ) {
        when (kind) {
            AllocationSourceKind.BANK_TRANSACTION -> bankTransactionId?.let { recomputeBankTransaction(it) }
            AllocationSourceKind.CASH_BOOK_ENTRY -> Unit

            // A till receipt is a clearing Bill, not a transaction with a residual behind it.
            AllocationSourceKind.TILL_RECEIPT -> Unit
        }
    }

    /**
     * An invoice, a contract instalment and an outgoing invoice each carry a residual, computed the
     * same way from the same surviving rows. The remaining targets are terminal — a fee or an
     * undocumented expense is settled by definition the moment it is booked.
     */
    private fun recomputeTargetResidual(
        kind: AllocationTargetKind,
        invoiceId: Long?,
        contractInstalmentId: Long?,
        salesInvoiceId: Long?,
    ) {
        when (kind) {
            AllocationTargetKind.INVOICE -> invoiceId?.let { recomputeInvoice(it) }
            AllocationTargetKind.CONTRACT_INSTALMENT -> contractInstalmentId?.let { recomputeInstalment(it) }
            AllocationTargetKind.SALES_INVOICE -> salesInvoiceId?.let { recomputeSalesInvoice(it) }
            AllocationTargetKind.CASH_TRANSIT,
            AllocationTargetKind.INTERNAL_TRANSFER,
            AllocationTargetKind.EXPENSE_NO_DOC,
            AllocationTargetKind.FEE,
            -> Unit
        }
    }

    private fun recomputeBankTransaction(transactionId: Long) {
        val entry = statements.transactionsByIds(listOf(transactionId))[transactionId] ?: return
        statements.setTransactionOpenAmount(
            transactionId,
            residualOf(entry.amount, repository.allocatedAmountsForBankTransaction(transactionId)),
        )
    }

    /** `amount_due` wins over the gross: it is what the supplier actually asks to be paid. */
    private fun recomputeInvoice(invoiceId: Long) {
        val invoice = invoices.findById(invoiceId) ?: return
        invoices.setOpenAmount(
            invoiceId,
            residualOf(
                invoice.header.amountDue ?: invoice.header.taxInclusiveTotal,
                repository.allocatedAmountsForInvoice(invoiceId),
            ),
        )
    }

    /** The AR mirror of [recomputeInvoice]: `amount_due` wins over the gross here too. */
    private fun recomputeSalesInvoice(salesInvoiceId: Long) {
        val invoice = salesInvoices.findById(salesInvoiceId) ?: return
        salesInvoices.setOpenAmount(
            salesInvoiceId,
            residualOf(
                invoice.totals.amountDue ?: invoice.totals.taxInclusiveTotal,
                repository.allocatedAmountsForSalesInvoice(salesInvoiceId),
            ),
        )
    }

    /**
     * The base is `expected_amount`, and an instalment without one keeps a **null** residual:
     * "nothing is expected" is not "nothing is owed", and a zero here would render it settled.
     */
    private fun recomputeInstalment(instalmentId: Long) {
        val instalment = contracts.findInstalment(instalmentId) ?: return
        contracts.setInstalmentOpenAmount(
            instalmentId,
            residualOf(instalment.expectedAmount, repository.allocatedAmountsForInstalment(instalmentId)),
        )
    }

    /**
     * Fail fast: an allocation whose declared source carries no id would write a row whose money came
     * from nowhere, and whose residual nothing would ever recompute.
     */
    private fun requireSourceId(allocation: NewAllocation) {
        when (allocation.sourceKind) {
            AllocationSourceKind.BANK_TRANSACTION ->
                require(allocation.bankTransactionId != null) { "BANK_TRANSACTION needs a bankTransactionId" }
            AllocationSourceKind.CASH_BOOK_ENTRY ->
                require(allocation.kassenbuchHeaderId != null) { "CASH_BOOK_ENTRY needs a kassenbuchHeaderId" }
            AllocationSourceKind.TILL_RECEIPT ->
                require(allocation.billId != null) { "TILL_RECEIPT needs a billId" }
        }
    }
}
