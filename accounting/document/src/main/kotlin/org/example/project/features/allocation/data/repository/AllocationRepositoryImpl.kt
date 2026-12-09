package org.example.project.features.allocation.data.repository

import kotlinx.datetime.LocalDateTime
import org.example.project.accounting.db.AccountingDatabases
import org.example.project.accounting.db.Payment_allocation
import org.example.project.db.DatabaseEngine
import org.example.project.features.allocation.domain.models.AllocationTargetLabels
import org.example.project.features.allocation.domain.models.NewAllocation
import org.example.project.features.allocation.domain.models.PaymentAllocationRecord
import org.example.project.features.allocation.domain.repository.AllocationRepository
import org.example.project.money.Decimal
import java.math.BigDecimal

/**
 * [AllocationRepository] on any [DatabaseEngine] (SQLite or PostgreSQL). Never opens a transaction.
 * `created_at` is stamped from [clock]; the insert reads the stored row back.
 *
 * Money crosses into the records as [BigDecimal] at the stored scale (the adapter decodes at scale 4) and is
 * written as [Decimal], which the adapter rounds HALF_UP to the column scale. `IN` lists are chunked at
 * [IN_LIST_CHUNK] ids. No existence check of the referenced rows: the service resolves every endpoint
 * before it writes, and the foreign keys refuse a dangling one.
 */
class AllocationRepositoryImpl(
    private val engine: DatabaseEngine,
    private val clock: () -> LocalDateTime,
) : AllocationRepository {
    private val queries = AccountingDatabases.create(engine.driver).allocationQueries

    override fun create(allocation: NewAllocation): PaymentAllocationRecord {
        queries.insertAllocation(
            sourceKind = allocation.sourceKind.name,
            bankTransactionId = allocation.bankTransactionId,
            kassenbuchHeaderId = allocation.kassenbuchHeaderId,
            billId = allocation.billId,
            targetKind = allocation.targetKind.name,
            invoiceId = allocation.invoiceId,
            salesInvoiceId = allocation.salesInvoiceId,
            contractInstalmentId = allocation.contractInstalmentId,
            counterKassenbuchHeaderId = allocation.counterKassenbuchHeaderId,
            counterBankAccountId = allocation.counterBankAccountId,
            amount = toMoney(allocation.amount),
            accountNo = allocation.accountNo,
            bookingText = allocation.bookingText,
            matchedBy = allocation.matchedBy.name,
            matchedSignal = allocation.matchedSignal,
            ruleId = allocation.ruleId,
            confidence = allocation.confidence?.let(::toMoney),
            note = allocation.note,
            createdAt = clock(),
            createdBy = allocation.createdBy,
        )
        return checkNotNull(findById(engine.sql.lastInsertId())) { "Inserted allocation not found" }
    }

    override fun findById(id: Long): PaymentAllocationRecord? = queries.selectById(id).executeAsOneOrNull()?.let(::toRecord)

    override fun byBankTransactions(transactionIds: Collection<Long>): Map<Long, List<PaymentAllocationRecord>> =
        chunked(transactionIds)
            .flatMap { chunk -> queries.selectByBankTransactions(chunk).executeAsList() }
            .map(::toRecord)
            .groupBy { checkNotNull(it.bankTransactionId) }

    override fun labelsFor(allocationIds: Collection<Long>): Map<Long, AllocationTargetLabels> =
        chunked(allocationIds)
            .flatMap { chunk ->
                queries
                    .selectLabels(chunk) { id, invoiceNumber, salesInvoiceNumber, contractName, dueDate ->
                        id to AllocationTargetLabels(invoiceNumber, salesInvoiceNumber, contractName, dueDate)
                    }.executeAsList()
            }.toMap()

    override fun countByMatchedBy(): Map<String, Long> = queries.countByMatchedBy { matchedBy, count -> matchedBy to count }.executeAsList().toMap()

    override fun countByMatchedSignal(): Map<String, Long> =
        queries
            .countByMatchedSignal { signal, count -> signal to count }
            .executeAsList()
            .mapNotNull { (signal, count) -> signal?.let { it to count } }
            .toMap()

    override fun delete(id: Long): Boolean = queries.deleteById(id).value > 0L

    override fun allocatedAmountsForBankTransaction(transactionId: Long): List<BigDecimal> =
        queries.selectAmountsForBankTransaction(transactionId).executeAsList().map(::toDecimal)

    override fun allocatedAmountsForInvoice(invoiceId: Long): List<BigDecimal> = queries.selectAmountsForInvoice(invoiceId).executeAsList().map(::toDecimal)

    override fun allocatedAmountsForSalesInvoice(salesInvoiceId: Long): List<BigDecimal> =
        queries.selectAmountsForSalesInvoice(salesInvoiceId).executeAsList().map(::toDecimal)

    override fun allocatedAmountsForInstalment(instalmentId: Long): List<BigDecimal> =
        queries.selectAmountsForInstalment(instalmentId).executeAsList().map(::toDecimal)

    override fun bankTransactionCountsByDocuments(documentIds: Collection<Long>): Map<Long, Int> {
        val counts = HashMap<Long, Int>()
        chunked(documentIds).forEach { chunk ->
            val incoming = queries.countBankTransactionsByInvoiceDocument(chunk) { documentId, transactions -> documentId to transactions }
            val outgoing = queries.countBankTransactionsBySalesInvoiceDocument(chunk) { documentId, transactions -> documentId to transactions }
            (incoming.executeAsList() + outgoing.executeAsList()).forEach { (documentId, transactions) ->
                counts.merge(checkNotNull(documentId), transactions.toInt(), Int::plus)
            }
        }
        return counts
    }

    override fun billExists(id: Long): Boolean = queries.selectBillId(id).executeAsOneOrNull() != null

    override fun kassenbuchEntryExists(id: Long): Boolean = queries.selectKassenbuchHeaderId(id).executeAsOneOrNull() != null

    private fun chunked(ids: Collection<Long>): List<List<Long>> = ids.distinct().chunked(IN_LIST_CHUNK)

    private fun toRecord(row: Payment_allocation): PaymentAllocationRecord =
        PaymentAllocationRecord(
            id = row.id,
            sourceKind = row.source_kind,
            bankTransactionId = row.bank_transaction_id,
            kassenbuchHeaderId = row.kassenbuch_header_id,
            billId = row.bill_id,
            targetKind = row.target_kind,
            invoiceId = row.invoice_id,
            salesInvoiceId = row.sales_invoice_id,
            contractInstalmentId = row.contract_instalment_id,
            counterKassenbuchHeaderId = row.counter_kassenbuch_header_id,
            counterBankAccountId = row.counter_bank_account_id,
            amount = toDecimal(row.amount),
            accountNo = row.account_no,
            bookingText = row.booking_text,
            matchedBy = row.matched_by,
            matchedSignal = row.matched_signal,
            ruleId = row.rule_id,
            confidence = row.confidence?.let(::toDecimal),
            note = row.note,
            createdAt = row.created_at,
            createdBy = row.created_by,
        )

    private fun toMoney(value: BigDecimal): Decimal = Decimal.parse(value.toPlainString())

    private fun toDecimal(value: Decimal): BigDecimal = BigDecimal(value.toPlainString())

    private companion object {
        const val IN_LIST_CHUNK = 500
    }
}
