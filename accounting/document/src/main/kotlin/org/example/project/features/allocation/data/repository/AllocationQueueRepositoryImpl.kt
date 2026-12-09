package org.example.project.features.allocation.data.repository

import kotlinx.datetime.LocalDateTime
import org.example.project.accounting.db.AccountingDatabases
import org.example.project.db.DatabaseEngine
import org.example.project.features.allocation.domain.models.PaymentAllocationRecord
import org.example.project.features.allocation.domain.repository.AllocationQueueRepository
import org.example.project.features.allocation.domain.repository.AllocationRepository
import org.example.project.features.allocation.domain.service.OpenResidual
import org.example.project.features.contract.domain.models.ContractInstalmentRecord
import org.example.project.features.contract.domain.repository.ContractRepository
import org.example.project.features.document.domain.models.BankStatementTransactionRecord
import org.example.project.features.document.domain.models.InvoiceRecord
import org.example.project.features.document.domain.repository.BankStatementRecordRepository
import org.example.project.features.document.domain.repository.InvoiceRecordRepository
import org.example.project.features.salesinvoice.domain.models.SalesInvoiceRecord
import org.example.project.features.salesinvoice.domain.repository.SalesInvoiceRecordRepository
import org.example.project.money.Decimal
import org.example.project.money.sum
import java.math.BigDecimal

/**
 * See [AllocationQueueRepository]: the shared queries of `AllocationQueue.sq` on any [DatabaseEngine], never
 * opening a transaction.
 *
 * Each page query returns the ids in page order; the rows are then read as records through the repository
 * that owns the table ([invoices], [salesInvoices], [contracts], [statements]) and put back in that order,
 * so there is one row mapper per table, not a second copy here.
 *
 * ## Why the open predicates coalesce
 *
 * Nothing writes `open_amount` on insert — `:accounting-banking`'s parser and `ParsedInvoiceWriter` both
 * create rows without it, and V94 only back-filled what existed when it ran. A plain `open_amount > 0`
 * would therefore stop listing everything imported after the deploy while looking perfectly healthy.
 * The predicates spell out the same fallback `AllocationWriter` computes (`OpenResidual`'s fragments).
 * The overpaid bucket is the deliberate exception — coalescing there would report a negative *stated*
 * total (a Gutschrift filed as a Rechnung) as an overpayment nobody made; see
 * [AllocationQueueRepository.overpaidInvoices].
 *
 * **Duplicates are filtered out** of the queue (`duplicate_of_transaction_id IS NULL`), per spec §6. The
 * revealable count that spec also asks for is not built yet — duplicates are currently invisible here
 * rather than collapsed behind a toggle.
 */
class AllocationQueueRepositoryImpl(
    engine: DatabaseEngine,
    private val allocations: AllocationRepository,
    private val invoices: InvoiceRecordRepository,
    private val salesInvoices: SalesInvoiceRecordRepository,
    private val contracts: ContractRepository,
    private val statements: BankStatementRecordRepository,
) : AllocationQueueRepository {
    private val queries = AccountingDatabases.create(engine.driver).allocationQueueQueries

    override fun queue(
        unassignedOnly: Boolean,
        bookedFrom: LocalDateTime?,
        limit: Int,
        offset: Long,
    ): List<BankStatementTransactionRecord> =
        inOrder(
            queries.selectQueueIds(flag(!unassignedOnly), bookedFrom, limit.toLong(), offset).executeAsList(),
            statements::transactionsByIds,
        )

    override fun countQueue(
        unassignedOnly: Boolean,
        bookedFrom: LocalDateTime?,
    ): Long = queries.countQueue(flag(!unassignedOnly), bookedFrom).executeAsOne()

    override fun openInvoices(
        supplierId: Long?,
        overdueAsOf: LocalDateTime?,
        bookedFrom: LocalDateTime?,
        limit: Int,
        offset: Long,
    ): List<InvoiceRecord> =
        inOrder(
            queries
                .selectOpenInvoiceIds(
                    anySupplier = flag(supplierId == null),
                    supplierId = supplierId ?: NO_ID,
                    overdueBefore = overdueAsOf?.let(OverdueCutoff::of),
                    bookedFrom = bookedFrom,
                    limit = limit.toLong(),
                    offset = offset,
                ).executeAsList(),
            invoices::findByIds,
        )

    override fun countOpenInvoices(
        supplierId: Long?,
        overdueAsOf: LocalDateTime?,
        bookedFrom: LocalDateTime?,
    ): Long =
        queries
            .countOpenInvoices(
                anySupplier = flag(supplierId == null),
                supplierId = supplierId ?: NO_ID,
                overdueBefore = overdueAsOf?.let(OverdueCutoff::of),
                bookedFrom = bookedFrom,
            ).executeAsOne()

    override fun overdueInvoiceIdsAmong(
        invoiceIds: Collection<Long>,
        overdueAsOf: LocalDateTime,
        bookedFrom: LocalDateTime?,
    ): Set<Long> =
        invoiceIds
            .distinct()
            .chunked(IN_LIST_CHUNK)
            .flatMap { chunk ->
                queries.selectOverdueInvoiceIdsAmong(chunk, OverdueCutoff.of(overdueAsOf), bookedFrom).executeAsList()
            }.toSet()

    override fun openSalesInvoices(
        debtorId: Long?,
        overdueAsOf: LocalDateTime?,
        bookedFrom: LocalDateTime?,
        limit: Int,
        offset: Long,
    ): List<SalesInvoiceRecord> =
        inOrder(
            queries
                .selectOpenSalesInvoiceIds(
                    anyDebtor = flag(debtorId == null),
                    debtorId = debtorId ?: NO_ID,
                    overdueBefore = overdueAsOf?.let(OverdueCutoff::of),
                    bookedFrom = bookedFrom,
                    limit = limit.toLong(),
                    offset = offset,
                ).executeAsList(),
            salesInvoices::findByIds,
        )

    override fun countOpenSalesInvoices(
        debtorId: Long?,
        overdueAsOf: LocalDateTime?,
        bookedFrom: LocalDateTime?,
    ): Long =
        queries
            .countOpenSalesInvoices(
                anyDebtor = flag(debtorId == null),
                debtorId = debtorId ?: NO_ID,
                overdueBefore = overdueAsOf?.let(OverdueCutoff::of),
                bookedFrom = bookedFrom,
            ).executeAsOne()

    override fun overpaidInvoices(
        bookedFrom: LocalDateTime?,
        limit: Int,
        offset: Long,
    ): List<InvoiceRecord> =
        inOrder(
            queries.selectOverpaidInvoiceIds(bookedFrom, limit.toLong(), offset).executeAsList(),
            invoices::findByIds,
        )

    override fun countOverpaidInvoices(bookedFrom: LocalDateTime?): Long = queries.countOverpaidInvoices(bookedFrom).executeAsOne()

    /**
     * The residual of every row [countOpenInvoices] counts — `open_amount`, else `amount_due`, else
     * `tax_inclusive_total`, the cascade the bucket filters on — added in [Decimal]. Summing `open_amount`
     * alone would report every freshly parsed invoice as worth nothing while still listing it as open.
     */
    override fun sumOpenInvoices(
        supplierId: Long?,
        overdueAsOf: LocalDateTime?,
        bookedFrom: LocalDateTime?,
    ): BigDecimal =
        queries
            .selectOpenInvoiceAmounts(
                anySupplier = flag(supplierId == null),
                supplierId = supplierId ?: NO_ID,
                overdueBefore = overdueAsOf?.let(OverdueCutoff::of),
                bookedFrom = bookedFrom,
            ).executeAsList()
            .mapNotNull { row -> OpenResidual.invoiceOpen(row.open_amount, row.amount_due, row.tax_inclusive_total) }
            .let(::total)

    /**
     * Only `open_amount`, and no coalescing: the overpaid bucket is defined by that column being below zero.
     * Reported as a magnitude: the stored residual is negative, and „Überzahlt −20,00 €" reads as a credit
     * rather than as an overpayment.
     */
    override fun sumOverpaidInvoices(bookedFrom: LocalDateTime?): BigDecimal =
        total(queries.selectOverpaidAmounts(bookedFrom).executeAsList().mapNotNull { it.open_amount }).negate()

    override fun openInstalments(
        bookedFrom: LocalDateTime?,
        limit: Int,
        offset: Long,
    ): List<ContractInstalmentRecord> =
        inOrder(
            queries.selectOpenInstalmentIds(bookedFrom, limit.toLong(), offset).executeAsList(),
            contracts::instalmentsByIds,
        )

    override fun countOpenInstalments(bookedFrom: LocalDateTime?): Long = queries.countOpenInstalments(bookedFrom).executeAsOne()

    override fun allocationsForTransactions(transactionIds: List<Long>): Map<Long, List<PaymentAllocationRecord>> =
        allocations.byBankTransactions(transactionIds)

    /**
     * The records of [ids], in the order of [ids] (the page order). A row deleted between the page and its read
     * (READ COMMITTED) is left out rather than failing a read-only list; the page is then one row short.
     */
    private fun <T> inOrder(
        ids: List<Long>,
        read: (Collection<Long>) -> Map<Long, T>,
    ): List<T> {
        if (ids.isEmpty()) return emptyList()
        val byId = read(ids)
        return ids.mapNotNull(byId::get)
    }

    /** Zero for an empty bucket, never null; exact, at the stored scale. */
    private fun total(amounts: List<Decimal>): BigDecimal = BigDecimal(amounts.sum().toPlainString())

    /** The `:anyX` flag: 1 switches the filter off. */
    private fun flag(off: Boolean): Long = if (off) 1L else 0L

    private companion object {
        const val IN_LIST_CHUNK = 500

        /** A placeholder bound when a filter is off (`:anyX = 1`); never compared. */
        const val NO_ID = -1L
    }
}
