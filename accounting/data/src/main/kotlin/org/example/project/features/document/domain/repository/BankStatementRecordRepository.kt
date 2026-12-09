package org.example.project.features.document.domain.repository

import kotlinx.datetime.LocalDateTime
import org.example.project.features.document.domain.models.BankStatementHeader
import org.example.project.features.document.domain.models.BankStatementRecord
import org.example.project.features.document.domain.models.BankStatementTransactionRecord
import org.example.project.features.document.domain.models.BankTransactionOnAccount
import org.example.project.features.document.domain.models.NewBankStatement
import org.example.project.features.document.domain.models.TransactionAllocationRecord
import java.math.BigDecimal

/**
 * The normalized bank-statement aggregate (`bank_statement` and its entries in `bank_statement_transaction`)
 * on any `DatabaseEngine`, as records. The "BANK STATEMENT AGGREGATE" section of the deleted frozen
 * `DocumentRepository` was its predecessor.
 *
 * It **never opens a transaction**: every call runs inside the caller's (`Transactor.run`).
 *
 * - **Stamps.** `created_at` and `updated_at` come from the implementation's injected clock. [create] stamps
 *   `created_at` and leaves `updated_at` null; [replaceTransactions] stamps `updated_at`. [updateHeader], the
 *   marks and the account assignments stamp nothing.
 * - **Entries are owned by the statement.** [replaceTransactions] deletes the whole set and inserts the new
 *   one. Deleting an entry also deletes its `payment_allocation` rows (ON DELETE CASCADE, and nothing
 *   recomputes the targets' residuals) and clears every other entry's duplicate pointer to it (ON DELETE SET
 *   NULL).
 * - **Batch reads** return a map keyed by the requested id; an id **absent** from the map has no such row.
 *   Lists are in id order unless a method says otherwise. `IN` lists are chunked at 500 ids.
 * - **Other tables.** [allocationsOn] reads `payment_allocation` and [transactionOnAccount] (with the sweep
 *   reads) joins `bank_statement`'s account: both read tables the allocation code owns and writes.
 * - **Write rows** are [BankTransactionRow], a top-level type shared with the test fixtures
 *   (`LegacyDocumentFixtures`), so a second copy cannot drift.
 */
interface BankStatementRecordRepository {
    /**
     * Inserts a statement and returns the stored row (`created_at` = now, `updated_at` null, no account, no
     * overlap). An unknown source document is refused by the foreign key.
     */
    fun create(statement: NewBankStatement): BankStatementRecord

    /** Replaces the 13 parsed header fields, nulls included. Stamps nothing. */
    fun updateHeader(
        id: Long,
        header: BankStatementHeader,
    )

    /**
     * Stamps `updated_at`, then replaces the statement's whole entry set with [rows] in order (an empty list
     * clears it). An unknown statement is `NoSuchElementException("Bank statement not found: …")`, thrown
     * before anything is deleted.
     */
    fun replaceTransactions(
        statementId: Long,
        rows: List<BankTransactionRow>,
    )

    fun findById(id: Long): BankStatementRecord?

    /** The earliest statement (by id) sourced from [documentId]: one upload may hold several. */
    fun firstBySourceDocument(documentId: Long): BankStatementRecord?

    /** [firstBySourceDocument] for many documents; a document without a statement is absent. */
    fun firstBySourceDocuments(documentIds: Collection<Long>): Map<Long, BankStatementRecord>

    /** The statement's entries in id order. */
    fun transactionsOf(statementId: Long): List<BankStatementTransactionRecord>

    /** The entries per statement, each list in id order; a statement without entries is absent. */
    fun transactionsOf(statementIds: Collection<Long>): Map<Long, List<BankStatementTransactionRecord>>

    /**
     * Every other statement of the same account, earliest id first, excluding [excludeId]. Matched on the
     * IBAN when there is one, else on the account number (MT940 often carries no IBAN); with neither there is
     * nothing to compare against and the list is empty. No period filter: the overlap decision is made by
     * the caller.
     */
    fun otherStatementsOfAccount(
        accountIban: String?,
        accountNumber: String?,
        excludeId: Long,
    ): List<BankStatementRecord>

    /** Earliest and latest `booking_date` of each statement's entries; a statement without entries is absent. */
    fun entryDateRanges(statementIds: Collection<Long>): Map<Long, Pair<LocalDateTime, LocalDateTime>>

    /** Sets the statement's overlap pointer, or clears it when [overlappingId] is null. */
    fun markOverlap(
        statementId: Long,
        overlappingId: Long?,
    )

    /** Sets the entry's duplicate pointer, or clears it when [duplicateOfId] is null. */
    fun markDuplicate(
        transactionId: Long,
        duplicateOfId: Long?,
    )

    /** Every statement without an own-account assignment, in id order. */
    fun unassigned(): List<BankStatementRecord>

    /**
     * Assigns [bankAccountId] only while the statement has no account (the condition is in the `UPDATE`, so
     * an assignment committed after the caller's read is never overwritten). True when a row changed.
     */
    fun assignIfUnassigned(
        statementId: Long,
        bankAccountId: Long,
    ): Boolean

    /** Assigns [bankAccountId], overwriting any assignment (the manual path). True when the statement exists. */
    fun assign(
        statementId: Long,
        bankAccountId: Long,
    ): Boolean

    /**
     * The statements of each account in period order: `period_start`, then `statement_date`, a missing value
     * first in both, then id. An account without statements is absent.
     */
    fun statementsOfAccounts(accountIds: Collection<Long>): Map<Long, List<BankStatementRecord>>

    /** The number of entries per statement; a statement without entries is absent (count 0). */
    fun transactionCounts(statementIds: Collection<Long>): Map<Long, Long>

    /** One page of the statement's entries in `value_date`, then id order. */
    fun transactionPage(
        statementId: Long,
        limit: Int,
        offset: Long,
    ): List<BankStatementTransactionRecord>

    fun countTransactions(statementId: Long): Long

    /** The existing entries among [transactionIds], by id, chunked at 500. */
    fun transactionsByIds(transactionIds: Collection<Long>): Map<Long, BankStatementTransactionRecord>

    /**
     * Writes the entry's allocation residual `open_amount` = [openAmount] (null clears it), nothing else; only
     * `AllocationWriter` calls it, with the residual it recomputed from the surviving allocations.
     */
    fun setTransactionOpenAmount(
        transactionId: Long,
        openAmount: BigDecimal?,
    )

    /** The entry with its statement's account; null for an unknown id. */
    fun transactionOnAccount(transactionId: Long): BankTransactionOnAccount?

    /** Every reversal entry the sweep has not stamped yet, in id order. */
    fun unsweptReversals(): List<BankTransactionOnAccount>

    /** Every non-reversal entry with `value_date` in [from]..[to] (both inclusive), in id order. */
    fun nonReversalsBetween(
        from: LocalDateTime,
        to: LocalDateTime,
    ): List<BankTransactionOnAccount>

    /** Stamps `reversal_processed_at` = [at] on every entry in [transactionIds]. */
    fun markReversalsProcessed(
        transactionIds: Collection<Long>,
        at: LocalDateTime,
    )

    /** The `payment_allocation` rows booked against any of [transactionIds], in allocation id order. */
    fun allocationsOn(transactionIds: Collection<Long>): List<TransactionAllocationRecord>
}
