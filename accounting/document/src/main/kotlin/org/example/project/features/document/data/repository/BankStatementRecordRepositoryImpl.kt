package org.example.project.features.document.data.repository

import kotlinx.datetime.LocalDateTime
import org.example.project.accounting.db.AccountingDatabases
import org.example.project.db.DatabaseEngine
import org.example.project.features.document.domain.models.BankStatementHeader
import org.example.project.features.document.domain.models.BankStatementRecord
import org.example.project.features.document.domain.models.BankStatementTransactionRecord
import org.example.project.features.document.domain.models.BankTransactionOnAccount
import org.example.project.features.document.domain.models.NewBankStatement
import org.example.project.features.document.domain.models.TransactionAllocationRecord
import org.example.project.features.document.domain.repository.BankStatementRecordRepository
import org.example.project.features.document.domain.repository.BankTransactionRow
import org.example.project.money.Decimal
import java.math.BigDecimal

/**
 * [BankStatementRecordRepository] on any [DatabaseEngine] (SQLite or PostgreSQL). Never opens a transaction
 * and catches nothing: a foreign-key refusal (an unknown source document, statement or account) fails the
 * caller's transaction. `created_at` and `updated_at` are stamped from [clock]; [create] reads the stored row
 * back.
 *
 * Money crosses into the records as [BigDecimal] at scale 4 (the adapters decode at it) and is written as
 * [Decimal], which the adapter rounds HALF_UP to scale 4. `IN` lists are chunked at [IN_LIST_CHUNK] ids; a
 * statement's (or document's) rows always land in one chunk, so the per-key id order survives.
 */
class BankStatementRecordRepositoryImpl(
    private val engine: DatabaseEngine,
    private val clock: () -> LocalDateTime,
) : BankStatementRecordRepository {
    private val db = AccountingDatabases.create(engine.driver)
    private val statements = db.bankStatementQueries
    private val entries = db.bankStatementTransactionQueries

    override fun create(statement: NewBankStatement): BankStatementRecord {
        val header = statement.header
        statements.insertStatement(
            sourceDocumentId = statement.sourceDocumentId,
            format = header.format,
            accountIban = header.accountIban,
            accountBic = header.accountBic,
            bankName = header.bankName,
            accountNumber = header.accountNumber,
            statementNumber = header.statementNumber,
            legalSequenceNumber = header.legalSequenceNumber,
            statementDate = header.statementDate,
            periodStart = header.periodStart,
            periodEnd = header.periodEnd,
            openingBalance = header.openingBalance?.let(::toMoney),
            closingBalance = header.closingBalance?.let(::toMoney),
            currency = header.currency,
            createdAt = clock(),
        )
        return checkNotNull(findById(engine.sql.lastInsertId())) { "Inserted bank statement not found" }
    }

    override fun updateHeader(
        id: Long,
        header: BankStatementHeader,
    ) {
        statements.updateHeader(
            format = header.format,
            accountIban = header.accountIban,
            accountBic = header.accountBic,
            bankName = header.bankName,
            accountNumber = header.accountNumber,
            statementNumber = header.statementNumber,
            legalSequenceNumber = header.legalSequenceNumber,
            statementDate = header.statementDate,
            periodStart = header.periodStart,
            periodEnd = header.periodEnd,
            openingBalance = header.openingBalance?.let(::toMoney),
            closingBalance = header.closingBalance?.let(::toMoney),
            currency = header.currency,
            id = id,
        )
    }

    /** The stamp comes first: its zero-row result refuses an unknown statement before anything is deleted. */
    override fun replaceTransactions(
        statementId: Long,
        rows: List<BankTransactionRow>,
    ) {
        if (statements.touchStatement(at = clock(), id = statementId).value == 0L) {
            throw NoSuchElementException("Bank statement not found: $statementId")
        }
        entries.deleteByStatement(statementId)
        rows.forEach { row -> insertEntry(statementId, row) }
    }

    override fun findById(id: Long): BankStatementRecord? = statements.selectById(id, ::toStatementRecord).executeAsOneOrNull()

    override fun firstBySourceDocument(documentId: Long): BankStatementRecord? =
        statements.selectFirstBySourceDocument(documentId, ::toStatementRecord).executeAsOneOrNull()

    /** Rows arrive in id order within a chunk and a document's rows share one chunk, so the first seen is the earliest. */
    override fun firstBySourceDocuments(documentIds: Collection<Long>): Map<Long, BankStatementRecord> {
        val byDocument = LinkedHashMap<Long, BankStatementRecord>()
        chunked(documentIds).forEach { chunk ->
            statements.selectBySourceDocuments(chunk, ::toStatementRecord).executeAsList().forEach { statement ->
                val documentId = statement.sourceDocumentId ?: return@forEach
                byDocument.putIfAbsent(documentId, statement)
            }
        }
        return byDocument
    }

    override fun transactionsOf(statementId: Long): List<BankStatementTransactionRecord> =
        entries.selectByStatement(statementId, ::toEntryRecord).executeAsList()

    override fun transactionsOf(statementIds: Collection<Long>): Map<Long, List<BankStatementTransactionRecord>> =
        chunked(statementIds)
            .flatMap { chunk -> entries.selectByStatements(chunk, ::toEntryRecord).executeAsList() }
            .groupBy { it.statementId }

    override fun otherStatementsOfAccount(
        accountIban: String?,
        accountNumber: String?,
        excludeId: Long,
    ): List<BankStatementRecord> =
        when {
            accountIban != null -> statements.selectOthersByIban(accountIban, excludeId, ::toStatementRecord).executeAsList()
            accountNumber != null -> statements.selectOthersByAccountNumber(accountNumber, excludeId, ::toStatementRecord).executeAsList()
            // With no account identity there is nothing to compare against; claiming an overlap would be a guess.
            else -> emptyList()
        }

    override fun entryDateRanges(statementIds: Collection<Long>): Map<Long, Pair<LocalDateTime, LocalDateTime>> =
        chunked(statementIds)
            .flatMap { chunk ->
                entries
                    .selectDateRanges(chunk) { statementId, earliest, latest ->
                        Triple(statementId, earliest, latest)
                    }.executeAsList()
            }.mapNotNull { (statementId, earliest, latest) ->
                if (earliest == null || latest == null) null else statementId to (earliest to latest)
            }.toMap()

    override fun markOverlap(
        statementId: Long,
        overlappingId: Long?,
    ) {
        statements.markOverlap(overlappingId = overlappingId, id = statementId)
    }

    override fun markDuplicate(
        transactionId: Long,
        duplicateOfId: Long?,
    ) {
        entries.markDuplicate(duplicateOfId = duplicateOfId, id = transactionId)
    }

    override fun unassigned(): List<BankStatementRecord> = statements.selectUnassigned(::toStatementRecord).executeAsList()

    override fun assignIfUnassigned(
        statementId: Long,
        bankAccountId: Long,
    ): Boolean = statements.assignIfUnassigned(accountId = bankAccountId, id = statementId).value > 0L

    override fun assign(
        statementId: Long,
        bankAccountId: Long,
    ): Boolean = statements.assign(accountId = bankAccountId, id = statementId).value > 0L

    /** An account's rows share one chunk, so each list keeps the query's period order. */
    override fun statementsOfAccounts(accountIds: Collection<Long>): Map<Long, List<BankStatementRecord>> =
        chunked(accountIds)
            .flatMap { chunk -> statements.selectByAccounts(chunk, ::toStatementRecord).executeAsList() }
            .groupBy { checkNotNull(it.bankAccountId) }

    override fun transactionCounts(statementIds: Collection<Long>): Map<Long, Long> =
        chunked(statementIds)
            .flatMap { chunk -> entries.countByStatements(chunk) { statementId, count -> statementId to count }.executeAsList() }
            .toMap()

    override fun transactionPage(
        statementId: Long,
        limit: Int,
        offset: Long,
    ): List<BankStatementTransactionRecord> = entries.selectPage(statementId, limit.toLong(), offset, ::toEntryRecord).executeAsList()

    override fun countTransactions(statementId: Long): Long = entries.countByStatement(statementId).executeAsOne()

    override fun transactionsByIds(transactionIds: Collection<Long>): Map<Long, BankStatementTransactionRecord> =
        chunked(transactionIds)
            .flatMap { chunk -> entries.selectByIds(chunk, ::toEntryRecord).executeAsList() }
            .associateBy { it.id }

    override fun setTransactionOpenAmount(
        transactionId: Long,
        openAmount: BigDecimal?,
    ) {
        entries.setOpenAmount(openAmount = openAmount?.let(::toMoney), id = transactionId)
    }

    override fun transactionOnAccount(transactionId: Long): BankTransactionOnAccount? =
        entries.selectOnAccount(transactionId, ::toEntryOnAccount).executeAsOneOrNull()

    override fun unsweptReversals(): List<BankTransactionOnAccount> = entries.selectUnsweptReversals(::toEntryOnAccount).executeAsList()

    override fun nonReversalsBetween(
        from: LocalDateTime,
        to: LocalDateTime,
    ): List<BankTransactionOnAccount> = entries.selectNonReversalsBetween(from, to, ::toEntryOnAccount).executeAsList()

    override fun markReversalsProcessed(
        transactionIds: Collection<Long>,
        at: LocalDateTime,
    ) {
        chunked(transactionIds).forEach { chunk -> entries.markReversalsProcessed(at = at, ids = chunk) }
    }

    /** Chunks are merged and re-sorted, so the whole result is in allocation id order. */
    override fun allocationsOn(transactionIds: Collection<Long>): List<TransactionAllocationRecord> =
        chunked(transactionIds)
            .flatMap { chunk -> entries.selectAllocationsOn(chunk, ::toAllocationRecord).executeAsList() }
            .sortedBy { it.id }

    private fun insertEntry(
        statementId: Long,
        row: BankTransactionRow,
    ) {
        entries.insertTransaction(
            statementId = statementId,
            bookingDate = row.bookingDate,
            valueDate = row.valueDate,
            amount = toMoney(row.amount),
            currency = row.currency,
            creditDebit = row.creditDebit,
            status = row.status,
            bankTxDomain = row.bankTxDomain,
            bankTxFamily = row.bankTxFamily,
            bankTxSubfamily = row.bankTxSubFamily,
            accountServicerReference = row.accountServicerReference,
            endToEndId = row.endToEndId,
            mandateId = row.mandateId,
            creditorId = row.creditorId,
            counterpartyName = row.counterpartyName,
            counterpartyIban = row.counterpartyIban,
            counterpartyBic = row.counterpartyBic,
            remittanceUnstructured = row.remittanceUnstructured,
            remittanceStructuredRef = row.remittanceStructuredRef,
            reversalIndicator = row.reversalIndicator,
            rawEntry = row.rawEntry,
        )
    }

    private fun chunked(ids: Collection<Long>): List<List<Long>> = ids.distinct().chunked(IN_LIST_CHUNK)

    @Suppress("LongParameterList")
    private fun toStatementRecord(
        id: Long,
        sourceDocumentId: Long?,
        bankAccountId: Long?,
        format: String,
        accountIban: String?,
        accountBic: String?,
        bankName: String?,
        accountNumber: String?,
        statementNumber: String?,
        legalSequenceNumber: String?,
        statementDate: LocalDateTime?,
        periodStart: LocalDateTime?,
        periodEnd: LocalDateTime?,
        openingBalance: Decimal?,
        closingBalance: Decimal?,
        currency: String,
        overlappingStatementId: Long?,
        createdAt: LocalDateTime,
        updatedAt: LocalDateTime?,
    ) = BankStatementRecord(
        id = id,
        sourceDocumentId = sourceDocumentId,
        bankAccountId = bankAccountId,
        format = format,
        accountIban = accountIban,
        accountBic = accountBic,
        bankName = bankName,
        accountNumber = accountNumber,
        statementNumber = statementNumber,
        legalSequenceNumber = legalSequenceNumber,
        statementDate = statementDate,
        periodStart = periodStart,
        periodEnd = periodEnd,
        openingBalance = openingBalance?.let(::toDecimal),
        closingBalance = closingBalance?.let(::toDecimal),
        currency = currency,
        overlappingStatementId = overlappingStatementId,
        createdAt = createdAt,
        updatedAt = updatedAt,
    )

    @Suppress("LongParameterList")
    private fun toEntryRecord(
        id: Long,
        statementId: Long,
        bookingDate: LocalDateTime,
        valueDate: LocalDateTime,
        amount: Decimal,
        currency: String,
        creditDebit: String,
        status: String?,
        bankTxDomain: String?,
        bankTxFamily: String?,
        bankTxSubFamily: String?,
        accountServicerReference: String?,
        endToEndId: String?,
        mandateId: String?,
        creditorId: String?,
        counterpartyName: String?,
        counterpartyIban: String?,
        counterpartyBic: String?,
        remittanceUnstructured: String?,
        remittanceStructuredRef: String?,
        reversalIndicator: Boolean,
        reversalProcessedAt: LocalDateTime?,
        rawEntry: String?,
        openAmount: Decimal?,
        duplicateOfTransactionId: Long?,
    ) = BankStatementTransactionRecord(
        id = id,
        statementId = statementId,
        bookingDate = bookingDate,
        valueDate = valueDate,
        amount = toDecimal(amount),
        currency = currency,
        creditDebit = creditDebit,
        status = status,
        bankTxDomain = bankTxDomain,
        bankTxFamily = bankTxFamily,
        bankTxSubFamily = bankTxSubFamily,
        accountServicerReference = accountServicerReference,
        endToEndId = endToEndId,
        mandateId = mandateId,
        creditorId = creditorId,
        counterpartyName = counterpartyName,
        counterpartyIban = counterpartyIban,
        counterpartyBic = counterpartyBic,
        remittanceUnstructured = remittanceUnstructured,
        remittanceStructuredRef = remittanceStructuredRef,
        reversalIndicator = reversalIndicator,
        reversalProcessedAt = reversalProcessedAt,
        rawEntry = rawEntry,
        openAmount = openAmount?.let(::toDecimal),
        duplicateOfTransactionId = duplicateOfTransactionId,
    )

    /** Every entry column, then the statement's `bank_account_id`, as the three joined reads select them. */
    @Suppress("LongParameterList")
    private fun toEntryOnAccount(
        id: Long,
        statementId: Long,
        bookingDate: LocalDateTime,
        valueDate: LocalDateTime,
        amount: Decimal,
        currency: String,
        creditDebit: String,
        status: String?,
        bankTxDomain: String?,
        bankTxFamily: String?,
        bankTxSubFamily: String?,
        accountServicerReference: String?,
        endToEndId: String?,
        mandateId: String?,
        creditorId: String?,
        counterpartyName: String?,
        counterpartyIban: String?,
        counterpartyBic: String?,
        remittanceUnstructured: String?,
        remittanceStructuredRef: String?,
        reversalIndicator: Boolean,
        reversalProcessedAt: LocalDateTime?,
        rawEntry: String?,
        openAmount: Decimal?,
        duplicateOfTransactionId: Long?,
        bankAccountId: Long?,
    ) = BankTransactionOnAccount(
        transaction =
            toEntryRecord(
                id,
                statementId,
                bookingDate,
                valueDate,
                amount,
                currency,
                creditDebit,
                status,
                bankTxDomain,
                bankTxFamily,
                bankTxSubFamily,
                accountServicerReference,
                endToEndId,
                mandateId,
                creditorId,
                counterpartyName,
                counterpartyIban,
                counterpartyBic,
                remittanceUnstructured,
                remittanceStructuredRef,
                reversalIndicator,
                reversalProcessedAt,
                rawEntry,
                openAmount,
                duplicateOfTransactionId,
            ),
        bankAccountId = bankAccountId,
    )

    /** [bankTransactionId] is non-null by the query's `IN` filter. */
    @Suppress("LongParameterList")
    private fun toAllocationRecord(
        id: Long,
        bankTransactionId: Long?,
        targetKind: String,
        invoiceId: Long?,
        salesInvoiceId: Long?,
        contractInstalmentId: Long?,
        amount: Decimal,
    ) = TransactionAllocationRecord(
        id = id,
        bankTransactionId = checkNotNull(bankTransactionId),
        targetKind = targetKind,
        invoiceId = invoiceId,
        salesInvoiceId = salesInvoiceId,
        contractInstalmentId = contractInstalmentId,
        amount = toDecimal(amount),
    )

    /** The one write conversion: [BigDecimal] to the engine's [Decimal]; the adapter rounds to scale 4. */
    private fun toMoney(value: BigDecimal): Decimal = Decimal.parse(value.toPlainString())

    /** The one read conversion: the stored [Decimal] (at scale 4) to [BigDecimal], keeping the scale. */
    private fun toDecimal(value: Decimal): BigDecimal = BigDecimal(value.toPlainString())

    private companion object {
        const val IN_LIST_CHUNK = 500
    }
}
