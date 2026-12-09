package org.example.project.features.document.data.service

import kotlinx.datetime.LocalDate
import kotlinx.datetime.LocalDateTime
import kotlinx.datetime.atTime
import org.example.project.banking.model.BankStatementFormat
import org.example.project.banking.model.BankTransaction
import org.example.project.core.locks.AccountingLocks
import org.example.project.db.WriteLock
import org.example.project.features.document.domain.models.BankStatementHeader
import org.example.project.features.document.domain.models.NewBankStatement
import org.example.project.features.document.domain.repository.BankStatementRecordRepository
import org.example.project.features.document.domain.repository.BankTransactionRow
import org.example.project.banking.model.BankStatement as ParsedBankStatement

/**
 * Writes a parsed [ParsedBankStatement] into the normalized bank-statement model — the bridge
 * between the format-agnostic `:accounting-banking` parser and this project's persistence.
 *
 * The dependency runs one way only: this module may use `:accounting-banking`, never the reverse. The class
 * takes a repository, a lock and a model and nothing else — no Ktor, no Koin — so it can be exercised
 * directly from a test.
 *
 * ### Ingest is serialised
 * [write] takes [AccountingLocks.STATEMENT_INGEST] as its first statement, before any read. Two
 * overlapping imports of one account running at the same time would otherwise each miss the other's
 * uncommitted entries, neither would mark the repeats, and a payment would reach the allocation queue
 * twice. Under READ COMMITTED every read after the lock sees what an earlier import committed.
 *
 * ### Amounts stay positive
 * Direction lives in the `credit_debit` column (`CREDIT` | `DEBIT`), matching ISO 20022's
 * `CdtDbtInd`. Nothing here negates a debit: a consumer that summed such a column would silently
 * subtract twice.
 *
 * ### Re-parsing replaces, it does not duplicate
 * Keyed on [BankStatementRecordRepository.firstBySourceDocument]: a statement already extracted
 * from the same source document is reused and its entries replaced. `source_document_id` is a
 * plain index, not unique, so without this a second parse of one upload would leave two statements
 * behind and every balance summed across them would double-count.
 *
 * ### Overlap is recorded, never resolved
 * A re-export covering a wider period is a different file against a different document, so neither
 * check above catches it. [StatementDuplicateMarker] runs last and records what repeats — it marks
 * and never removes, so a consumer must filter on `duplicate_of_transaction_id`.
 *
 * Never opens a transaction; requires an ambient write transaction.
 */
class ParsedStatementWriter(
    private val statements: BankStatementRecordRepository,
    private val writeLock: WriteLock,
) {
    private val duplicateMarker = StatementDuplicateMarker(statements)

    /**
     * Persists [statement] against [sourceDocumentId]. Returns the statement id, whether it was
     * created or replaced.
     */
    fun write(
        statement: ParsedBankStatement,
        sourceDocumentId: Long,
    ): Long {
        writeLock.lock(AccountingLocks.STATEMENT_INGEST)
        val header = headerOf(statement)
        val statementId =
            statements.firstBySourceDocument(sourceDocumentId)?.id?.also { statements.updateHeader(it, header) }
                ?: statements.create(NewBankStatement(sourceDocumentId, header)).id

        statements.replaceTransactions(statementId, statement.transactions.map(::toRow))
        duplicateMarker.mark(checkNotNull(statements.findById(statementId)) { "Written bank statement $statementId not found" })
        return statementId
    }

    /**
     * Every parsed header field, the nulls included, for both the create and the update: the parse result
     * is a complete picture of the statement, so a term absent from a re-issued export is cleared rather
     * than left stale. `sourceDocumentId` is identity rather than content and is not part of it.
     */
    private fun headerOf(statement: ParsedBankStatement) =
        BankStatementHeader(
            format = formatCode(statement.format),
            accountIban = statement.accountIban,
            accountBic = statement.accountBic,
            bankName = statement.bankName,
            accountNumber = statement.accountNumber,
            statementNumber = statement.statementNumber,
            legalSequenceNumber = statement.legalSequenceNumber,
            statementDate = statement.statementDate?.atStartOfDay(),
            periodStart = statement.periodStart?.atStartOfDay(),
            periodEnd = statement.periodEnd?.atStartOfDay(),
            openingBalance = statement.openingBalance,
            closingBalance = statement.closingBalance,
            currency = statement.currency,
        )

    /** The column's vocabulary, which is lower-case and not the enum's name. */
    private fun formatCode(format: BankStatementFormat): String =
        when (format) {
            BankStatementFormat.CAMT053 -> "camt053"
            BankStatementFormat.MT940 -> "mt940"
            BankStatementFormat.PDF -> "pdf"
            BankStatementFormat.MANUAL -> "manual"
        }

    private fun toRow(entry: BankTransaction) =
        BankTransactionRow(
            bookingDate = entry.bookingDate.atStartOfDay(),
            valueDate = entry.valueDate.atStartOfDay(),
            amount = entry.amount,
            currency = entry.currency,
            creditDebit = entry.creditDebit.name,
            status = entry.status,
            bankTxDomain = entry.bankTxDomain,
            bankTxFamily = entry.bankTxFamily,
            bankTxSubFamily = entry.bankTxSubFamily,
            accountServicerReference = entry.accountServicerReference,
            endToEndId = entry.endToEndId,
            mandateId = entry.mandateId,
            creditorId = entry.creditorId,
            counterpartyName = entry.counterpartyName,
            counterpartyIban = entry.counterpartyIban,
            counterpartyBic = entry.counterpartyBic,
            remittanceUnstructured = entry.remittanceUnstructured,
            remittanceStructuredRef = entry.remittanceStructuredRef,
            reversalIndicator = entry.reversalIndicator,
            rawEntry = entry.rawEntry,
        )

    /** The model carries dates as [LocalDate]; the columns are `datetime`, so midnight it is. */
    private fun LocalDate.atStartOfDay(): LocalDateTime = atTime(0, 0)
}
