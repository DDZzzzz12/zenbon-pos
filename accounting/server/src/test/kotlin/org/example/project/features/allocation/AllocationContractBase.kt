package org.example.project.features.allocation

import kotlinx.coroutines.runBlocking
import kotlinx.datetime.LocalDateTime
import org.example.project.db.DatabaseEngine
import org.example.project.features.allocation.data.repository.AllocationQueueRepositoryImpl
import org.example.project.features.allocation.data.repository.AllocationRepositoryImpl
import org.example.project.features.allocation.data.service.AllocationWriter
import org.example.project.features.allocation.domain.models.AllocationMatchedBy
import org.example.project.features.allocation.domain.models.AllocationSourceKind
import org.example.project.features.allocation.domain.models.AllocationTargetKind
import org.example.project.features.allocation.domain.models.NewAllocation
import org.example.project.features.contract.data.repository.ContractRepositoryImpl
import org.example.project.features.document.data.repository.BankStatementRecordRepositoryImpl
import org.example.project.features.document.data.repository.InvoiceRecordRepositoryImpl
import org.example.project.features.issuereport.RecordingWriteLock
import org.example.project.features.salesinvoice.data.repository.SalesInvoiceRecordRepositoryImpl
import org.example.project.features.supplier.AccountingTestRows
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import java.math.BigDecimal

/**
 * The engine and the allocation stack every allocation contract runs on: a fresh, empty database with the
 * accounting schema per test ([newEngine]), the shop stub, and the production repositories, writer and queue
 * over it. Every call runs inside the engine's own transaction, as the services run it.
 */
abstract class AllocationContractBase {
    abstract fun newEngine(): DatabaseEngine

    /** Cleanup that must run once the engine is closed (deleting a database file). */
    protected open fun afterEngineClosed() = Unit

    protected lateinit var engine: DatabaseEngine
    protected lateinit var lock: RecordingWriteLock
    protected lateinit var allocations: AllocationRepositoryImpl
    protected lateinit var invoices: InvoiceRecordRepositoryImpl
    protected lateinit var salesInvoices: SalesInvoiceRecordRepositoryImpl
    protected lateinit var contracts: ContractRepositoryImpl
    protected lateinit var statements: BankStatementRecordRepositoryImpl
    protected lateinit var writer: AllocationWriter
    protected lateinit var queue: AllocationQueueRepositoryImpl
    protected var now: LocalDateTime = LocalDateTime.parse("2026-07-01T08:00:00")

    @BeforeEach
    fun setUpAllocationStack() {
        engine = newEngine()
        lock = RecordingWriteLock(engine.writeLock)
        allocations = AllocationRepositoryImpl(engine) { now }
        invoices = InvoiceRecordRepositoryImpl(engine) { now }
        salesInvoices = SalesInvoiceRecordRepositoryImpl(engine, { now })
        contracts = ContractRepositoryImpl(engine) { now }
        statements = BankStatementRecordRepositoryImpl(engine) { now }
        writer = AllocationWriter(allocations, invoices, salesInvoices, contracts, statements, lock)
        queue = AllocationQueueRepositoryImpl(engine, allocations, invoices, salesInvoices, contracts, statements)
        write { AccountingTestRows.shop(engine) }
    }

    @AfterEach
    fun closeAllocationStack() {
        engine.close()
        afterEngineClosed()
    }

    protected fun <T> write(block: () -> T): T = runBlocking { engine.transactor.run(write = true, block = block) }

    protected fun <T> read(block: () -> T): T = runBlocking { engine.transactor.run(block = block) }

    protected fun at(text: String): LocalDateTime = LocalDateTime.parse(text)

    /** A statement assigned to one of our accounts (the same account on every call), returning its id. */
    protected fun resolvedStatement(): Long =
        write {
            val statement = AccountingTestRows.bankStatement(engine, AccountingTestRows.document(engine, fileType = "BANK_STATEMENT"), null)
            AccountingTestRows.assignStatement(engine, statement, ourAccount())
            statement
        }

    private var accountId: Long? = null

    private fun ourAccount(): Long = accountId ?: AccountingTestRows.bankAccount(engine, "DE89370400440532013000").also { accountId = it }

    /** An entry of [amount] on a resolved statement, returning its id. */
    protected fun entry(
        amount: String,
        valueDate: String = "2026-03-10T00:00:00",
        openAmount: String? = null,
    ): Long {
        val statement = resolvedStatement()
        return write { AccountingTestRows.bankTransaction(engine, statement, amount, at(valueDate), openAmount) }
    }

    protected fun bankTo(
        kind: AllocationTargetKind,
        transactionId: Long?,
        amount: String,
        invoiceId: Long? = null,
        salesInvoiceId: Long? = null,
        instalmentId: Long? = null,
    ) = NewAllocation(
        sourceKind = AllocationSourceKind.BANK_TRANSACTION,
        targetKind = kind,
        amount = BigDecimal(amount),
        matchedBy = AllocationMatchedBy.MANUAL,
        bankTransactionId = transactionId,
        invoiceId = invoiceId,
        salesInvoiceId = salesInvoiceId,
        contractInstalmentId = instalmentId,
    )

    protected fun invoiceOpen(id: Long): BigDecimal? = read { invoices.findById(id)!!.openAmount }

    protected fun entryOpen(id: Long): BigDecimal? = read { statements.transactionsByIds(listOf(id)).getValue(id).openAmount }

    protected fun salesInvoiceOpen(id: Long): BigDecimal? = read { salesInvoices.findById(id)!!.totals.openAmount }

    protected fun instalmentOpen(id: Long): BigDecimal? = read { contracts.findInstalment(id)!!.openAmount }
}
