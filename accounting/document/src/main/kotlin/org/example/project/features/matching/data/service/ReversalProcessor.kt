package org.example.project.features.matching.data.service

import kotlinx.datetime.DateTimeUnit
import kotlinx.datetime.LocalDate
import kotlinx.datetime.LocalDateTime
import kotlinx.datetime.atTime
import kotlinx.datetime.minus
import org.example.project.features.allocation.data.service.AllocationWriter
import org.example.project.features.document.domain.models.BankTransactionOnAccount
import org.example.project.features.document.domain.models.TransactionAllocationRecord
import org.example.project.features.document.domain.repository.BankStatementRecordRepository
import org.example.project.utils.formatter.currentTimeStamp

/**
 * Un-allocates what a returned direct debit undid.
 *
 * Spec §7 in one line: *a transaction with `reversal_indicator` voids the allocations of the entry
 * it reverses, returning the invoice to open.* Without it the worst failure in this feature happens
 * quietly — the money came back, the supplier is still owed, and the open-item list says everything
 * is settled. Nobody goes looking for a problem the system says does not exist.
 *
 * Which entry a reversal reverses is [findReversedEntry]'s decision, and **no pairing means no
 * voiding**: the reversal is left in the assignment queue for a human. Voiding the wrong entry would
 * un-pay an invoice that *was* paid, which is the same invisible wrong state in the opposite
 * direction.
 *
 * ## Every swept reversal is stamped, including one that paired with nothing
 *
 * The sweep has looked and found nothing, which is a conclusion rather than a failure — re-deciding
 * it every night would never reach a different answer. The marker also carries the case it exists
 * for: an operator may decide the *return* was itself the error and re-allocate the original by
 * hand, and without the `reversal_processed_at` stamp the next sweep would undo
 * their work again, silently, forever.
 *
 * A reversal on a statement with no bank account is skipped **without** being stamped, so it is
 * swept once an operator resolves the statement. That is 5a's eligibility rule reused; [isEligible]
 * itself cannot be called here, because it rejects every reversal by definition — that a reversal
 * settles no invoice is exactly why this class exists.
 *
 * **Runs in the caller's write transaction** and never opens its own: the voids, the residuals they
 * restore and the markers that stop them repeating must commit together. The caller takes
 * `AccountingLocks.ALLOCATION_LEDGER` first (`ReversalJobExecutor`, the sweep's one lock owner). The reads
 * and the stamp go through [BankStatementRecordRepository] (the reversals, the candidate window, the
 * allocations, and the stamp, each chunked at 500 ids); the voids go through [AllocationWriter.remove],
 * on records too, so the processor runs on any engine.
 *
 * **Order: the stamp is last.** The writer rewrites only the *reversed* entries
 * (`reversal_indicator = FALSE`) and the stamp updates only the *reversals*
 * (`reversal_indicator = TRUE`), so the two row sets are disjoint; the stamp concludes the sweep.
 */
class ReversalProcessor(
    private val writer: AllocationWriter,
    private val statements: BankStatementRecordRepository,
) {
    /**
     * Sweeps every reversal not yet concluded on, and returns **how many allocations were voided** —
     * not how many reversals were looked at, because that is the number an operator would want
     * explained. [sweepAndReport] returns the allocations themselves.
     */
    fun sweep(now: LocalDateTime = currentTimeStamp()): Int = sweepAndReport(now).size

    /**
     * Sweeps every reversal not yet concluded on, and returns **the allocations it voided**, each
     * with the reversal that caused it and the target that is open again.
     *
     * Returned rather than logged here: this class runs inside the caller's transaction and the
     * audit writer opens its own, so recording is the caller's step, taken once the voids have
     * committed. Without it a Rücklastschrift re-opened an invoice with nothing on record saying so.
     *
     * Voiding goes through [AllocationWriter.remove] rather than a delete, so both residuals are
     * recomputed by the one path `ResidualInvariantTest` proves honest. A direct delete would fall
     * outside it and leave an invoice showing as settled with nothing allocated to it.
     */
    fun sweepAndReport(now: LocalDateTime = currentTimeStamp()): List<VoidedAllocation> {
        val reversals = unsweptReversals().filter { it.facts.hasBankAccount }
        if (reversals.isEmpty()) return emptyList()

        val candidates = candidatesAround(reversals.map { it.facts.valueDate })
        // reversed entry id -> the reversal that undid it
        val reversalOf =
            reversals
                .mapNotNull { reversal ->
                    findReversedEntry(reversal.facts, candidates[reversal.bankAccountId].orEmpty())
                        ?.let { reversed -> reversed.id to reversal.facts.id }
                }.toMap()

        val voided = voidAllocationsOf(reversalOf)
        stamp(reversals.map { it.facts.id }, now)
        return voided
    }

    /**
     * Voids each allocation on a reversed entry, in allocation id order, through the writer. The read
     * runs in the same transaction, so an allocation made earlier in it is still found.
     */
    private fun voidAllocationsOf(reversalOf: Map<Long, Long>): List<VoidedAllocation> =
        statements.allocationsOn(reversalOf.keys).map { allocation ->
            val record = allocation.toVoided(reversalOf)
            writer.remove(allocation.id)
            record
        }

    /** What the audit record needs, read off the row before it is deleted. */
    private fun TransactionAllocationRecord.toVoided(reversalOf: Map<Long, Long>): VoidedAllocation =
        VoidedAllocation(
            allocationId = id,
            reversedTransactionId = bankTransactionId,
            reversalTransactionId = reversalOf.getValue(bankTransactionId),
            targetKind = targetKind,
            targetId = invoiceId ?: salesInvoiceId ?: contractInstalmentId,
            amount = amount,
        )

    /**
     * Marks the reversals as concluded on. A bookkeeping fact about the sweep rather than part of the
     * money it moved, and the last write of the sweep (see the class KDoc).
     */
    private fun stamp(
        reversalIds: List<Long>,
        now: LocalDateTime,
    ) {
        statements.markReversalsProcessed(reversalIds, now)
    }

    /** The reversals no sweep has drawn a conclusion about yet, with their statement's account. */
    private fun unsweptReversals(): List<SweepCandidate> =
        statements.unsweptReversals().map { entry ->
            SweepCandidate(facts = entry.toReversalFacts(), bankAccountId = entry.bankAccountId)
        }

    /**
     * Everything that could be the entry a reversal reverses, grouped by **which of our accounts it
     * is on**.
     *
     * The grouping is a guard, not an optimisation: a return arrives on the account the debit left,
     * so an entry on a different account of ours is not what it undoes — and under signal 3, which
     * has no identifier behind it, two of our accounts paying the same supplier the same amount is
     * an ordinary thing that must not become a coin flip.
     *
     * Reversals are excluded here as well as in [findReversedEntry] so the window read stays small;
     * the rule keeps its own guard because it is pure and must hold whatever it is handed.
     */
    private fun candidatesAround(reversalDates: List<LocalDate>): Map<Long?, List<TransactionFacts>> {
        val earliest = reversalDates.min().minus(REVERSAL_WINDOW_DAYS, DateTimeUnit.DAY).atTime(0, 0)
        val latest = reversalDates.max().atTime(END_OF_DAY_HOUR, END_OF_DAY_MINUTE)
        return statements
            .nonReversalsBetween(earliest, latest)
            .groupBy({ it.bankAccountId }, { it.toReversalFacts() })
    }

    /** Only the fields [findReversedEntry] reads; `hasBankAccount` is the statement's assignment. */
    private fun BankTransactionOnAccount.toReversalFacts(): TransactionFacts =
        TransactionFacts(
            id = transaction.id,
            valueDate = transaction.valueDate.date,
            amount = transaction.amount,
            creditDebit = transaction.creditDebit,
            counterpartyIban = transaction.counterpartyIban,
            endToEndId = transaction.endToEndId,
            accountServicerReference = transaction.accountServicerReference,
            reversalIndicator = transaction.reversalIndicator,
            hasBankAccount = bankAccountId != null,
        )

    /** A reversal and the account it arrived on — the two things the sweep pairs it by. */
    private data class SweepCandidate(
        val facts: TransactionFacts,
        val bankAccountId: Long?,
    )

    private companion object {
        const val END_OF_DAY_HOUR = 23
        const val END_OF_DAY_MINUTE = 59
    }
}
