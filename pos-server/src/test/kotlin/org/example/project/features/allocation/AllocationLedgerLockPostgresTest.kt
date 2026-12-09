package org.example.project.features.allocation

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import org.example.project.core.domain.dto.allocation.AllocationDto
import org.example.project.core.domain.dto.bill.BillDto
import org.example.project.core.domain.dto.document.DocumentDto
import org.example.project.core.domain.dto.payment.PaymentDto
import org.example.project.core.domain.dto.salesinvoice.SalesInvoiceDto
import org.example.project.core.domain.enums.salesinvoice.SalesInvoiceStatus
import org.example.project.core.error.PosErrorCode
import org.example.project.core.locks.AccountingLocks
import org.example.project.db.DatabaseEngine
import org.example.project.db.Transactor
import org.example.project.features.allocation.data.service.AllocationWriter
import org.example.project.features.bill.data.service.BillNumberTracker
import org.example.project.features.bill.domain.service.BillService
import org.example.project.features.document.data.service.InvoiceAggregateLoader
import org.example.project.features.document.data.service.InvoiceCancellationServiceImpl
import org.example.project.features.document.data.service.InvoiceStornoResolver
import org.example.project.features.document.domain.repository.BankStatementRecordRepository
import org.example.project.features.document.domain.repository.InvoiceRecordRepository
import org.example.project.features.employee.domain.models.EmployeeRecord
import org.example.project.features.matching.data.service.ReversalProcessor
import org.example.project.features.salesinvoice.domain.service.InvoiceBuyer
import org.example.project.features.salesinvoice.domain.service.SalesInvoiceService
import org.example.project.features.scheduler.data.service.executors.ReversalJobExecutor
import org.example.project.infrastructure.errors.PosException
import org.example.project.testutils.seed.TestDbScope
import org.example.project.testutils.seed.accounting.alloc
import org.example.project.testutils.seed.accounting.allocationService
import org.example.project.testutils.seed.accounting.salesInvoice
import org.example.project.testutils.seed.closing.ClosingDocuments
import org.example.project.testutils.seed.createProduct
import org.example.project.testutils.seed.invoicing.deviceTerminal
import org.example.project.testutils.seed.invoicing.invoicingTestApp
import org.example.project.testutils.seed.operationAuditor
import org.example.project.testutils.seed.races.LedgerRaces
import org.example.project.testutils.seed.races.RaceDatabase
import org.example.project.testutils.seed.sales.receivablePaymentType
import org.example.project.testutils.seed.transactionAuditService
import org.example.project.utils.formatter.currentTimeStamp
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import org.koin.core.context.GlobalContext
import java.math.BigDecimal
import java.sql.Connection
import java.util.concurrent.TimeUnit
import kotlin.test.assertEquals
import kotlin.test.assertIs

/**
 * Every write of the allocation ledger serialises on `AccountingLocks.ALLOCATION_LEDGER` (advisory lock 4004),
 * taken as the first statement of its transaction.
 *
 * The headroom check, the target's status check and the residual recompute are read-modify-writes: two
 * allocations onto one target would each recompute from their own view (a lost update), and an allocation and
 * a cancellation could both pass their checks. Here a side connection holds lock 4004 while each write path
 * runs through the real service on the case's engine: it must be seen waiting on the key (in `pg_locks`, polled,
 * never timed), and once the lock is released it must complete.
 *
 * The **service** must take the key before its own checks, not only the writer before its recompute: in the
 * `…refused…` legs the side connection, while it holds the key, changes what the check reads (lowers the source's
 * residual, cancels the target, deletes the allocation) and commits. A service that checked before waiting would
 * pass on the stale state and the writer would then write it; with the key first, the check sees the committed
 * change and refuses, and each such leg asserts the specific refusal code and that nothing was written. That the till
 * settlement and the AR cancellation take the key first is pinned (call order) by `SalesInvoiceLedgerLockFirstTest`.
 *
 * A **Postgres** test on purpose: the advisory lock is a no-op on SQLite. On `TestDb` since step 5 S4o (it ran on
 * the old Postgres test helper + the Exposed bridge before).
 *
 * The AR cancellation and till settlement legs build the production `SalesInvoiceService` from the app's Koin
 * ([invoicingTestApp], for those legs only). The till legs also race two settlements of one receivable: the second
 * must be refused, not overpay it.
 *
 * RED without the `writeLock.lock(AccountingLocks.ALLOCATION_LEDGER)` calls (service, writer, cancellation, AR
 * cancellation, sweep executor): each write completes while the lock is held elsewhere, which the waiter poll reports
 * ("a writer ended instead of waiting"). RED with only the service's three calls removed (the writer's kept): the four
 * `…refused…` legs let the stale write through.
 */
@Tag("testdb")
@Timeout(value = 180, unit = TimeUnit.SECONDS, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
@DisplayName("The allocation ledger lock (Postgres)")
class AllocationLedgerLockPostgresTest {
    private val ledgerLockId = AccountingLocks.ALLOCATION_LEDGER.id

    private lateinit var db: TestDbScope
    private lateinit var races: LedgerRaces
    private lateinit var admin: EmployeeRecord

    private val allocations by lazy { db.seed.allocationService() }

    /** A fresh database with a shop and an admin, the lock wait bounded; [block] runs against it. */
    private fun scenario(block: suspend () -> Unit) {
        TestDbScope.open().use { scope ->
            open(scope)
            runBlocking { block() }
        }
    }

    /** As [scenario], with the whole app running on the same database (sales invoices and bills come from its Koin). */
    private fun appScenario(block: suspend (SalesInvoiceService) -> Unit) {
        invoicingTestApp(setupData = { open(it) }) { _, _ ->
            try {
                block(GlobalContext.get().get())
            } finally {
                // A clearing bill's reserved number would leak into the next case otherwise (the tracker needs Koin).
                BillNumberTracker.clearAll()
            }
        }
    }

    private fun open(scope: TestDbScope) {
        db = scope
        val database = RaceDatabase(scope.postgres)
        database.boundLockWaits()
        races = LedgerRaces(database)
        scope.seed.shop()
        admin = scope.seed.admin()
    }

    @Test
    fun `an allocation waits for the ledger lock, then writes both residuals`() =
        scenario {
            val transactionId = db.alloc.newResolvedBankTransaction(BigDecimal("100.0000")).id
            val invoiceId = db.alloc.newInvoice(BigDecimal("80.0000")).id
            val request = bankToInvoice(transactionId, invoiceId, "30.00")

            val response = whileLedgerHeld("the allocation") { allocations.create(request, createdBy = null) }

            assertEquals("70.0000", response.sourceOpenAmount)
            assertEquals("50.0000", response.targetOpenAmount)
        }

    @Test
    fun `an allocation is refused when the residual it waited for dropped below its amount`() =
        scenario {
            val transactionId = db.alloc.newResolvedBankTransaction(BigDecimal("100.0000")).id
            val invoiceId = db.alloc.newInvoice(BigDecimal("80.0000")).id
            val request = bankToInvoice(transactionId, invoiceId, "30.00")

            val failure =
                runCatching {
                    whileLedgerHeld("the allocation", whileHeld = lowerSource(transactionId, "10.0000")) {
                        allocations.create(request, createdBy = null)
                    }
                }.exceptionOrNull()

            assertRefused(PosErrorCode.ALLOCATION_EXCEEDS_SOURCE, failure)
            assertEquals(null, invoiceOpen(invoiceId), "nothing was allocated: no residual was ever computed")
            assertEquals(0L, allocationRows(), "the refused allocation wrote no allocation row")
        }

    @Test
    fun `a batch is refused when the residual it waited for dropped below its sum`() =
        scenario {
            val transactionId = db.alloc.newResolvedBankTransaction(BigDecimal("100.0000")).id
            val invoices =
                listOf(
                    db.alloc.newInvoice(BigDecimal("20.0000"), "RE-BATCH-1").id,
                    db.alloc.newInvoice(BigDecimal("20.0000"), "RE-BATCH-2").id,
                )
            val batch = invoices.map { bankToInvoice(transactionId, it, "20.00") }

            val failure =
                runCatching {
                    whileLedgerHeld("the batch", whileHeld = lowerSource(transactionId, "30.0000")) {
                        allocations.createAll(batch, createdBy = null)
                    }
                }.exceptionOrNull()

            assertRefused(PosErrorCode.ALLOCATION_EXCEEDS_SOURCE, failure)
            invoices.forEach { assertEquals(null, invoiceOpen(it), "nothing of the batch was written: no residual was ever computed") }
            assertEquals(0L, allocationRows(), "the refused batch wrote no allocation row")
        }

    @Test
    fun `an allocation is refused when its target was cancelled while it waited`() =
        scenario {
            val transactionId = db.alloc.newResolvedBankTransaction(BigDecimal("100.0000")).id
            val salesInvoiceId = db.alloc.newSalesInvoice(BigDecimal("50.0000"), "RG-LOCK-00001").id
            val request =
                AllocationDto.CreateRequestDto(
                    sourceKind = "BANK_TRANSACTION",
                    targetKind = "SALES_INVOICE",
                    amount = "10.00",
                    bankTransactionId = transactionId,
                    salesInvoiceId = salesInvoiceId,
                )

            val failure =
                runCatching {
                    whileLedgerHeld(
                        "the allocation",
                        whileHeld = { side -> side.update("UPDATE sales_invoice SET status = 'CANCELLED' WHERE id = $salesInvoiceId") },
                    ) { allocations.create(request, createdBy = null) }
                }.exceptionOrNull()

            assertRefused(PosErrorCode.ALLOCATION_TARGET_NOT_OPEN, failure)
            assertEquals(0L, allocationRows(), "the refused allocation wrote no allocation row")
        }

    @Test
    fun `a reversal of an allocation deleted while it waited is not found`() =
        scenario {
            val transactionId = db.alloc.newResolvedBankTransaction(BigDecimal("40.0000")).id
            val invoiceId = db.alloc.newInvoice(BigDecimal("40.0000")).id
            val allocationId = allocations.create(bankToInvoice(transactionId, invoiceId, "40.00"), createdBy = null).allocation.id

            val failure =
                runCatching {
                    whileLedgerHeld(
                        "the reversal",
                        whileHeld = { side -> side.update("DELETE FROM payment_allocation WHERE id = $allocationId") },
                    ) { allocations.reverse(allocationId, reversedBy = null) }
                }.exceptionOrNull()

            assertRefused(PosErrorCode.RESOURCE_NOT_FOUND, failure)
        }

    @Test
    fun `a reversal waits for the ledger lock, then restores both residuals`() =
        scenario {
            val transactionId = db.alloc.newResolvedBankTransaction(BigDecimal("40.0000")).id
            val invoiceId = db.alloc.newInvoice(BigDecimal("40.0000")).id
            val allocationId = allocations.create(bankToInvoice(transactionId, invoiceId, "40.00"), createdBy = null).allocation.id
            assertEquals(BigDecimal("0.0000"), invoiceOpen(invoiceId), "the allocation consumed the invoice before the reversal")

            whileLedgerHeld("the reversal") { allocations.reverse(allocationId, reversedBy = null) }

            assertEquals(BigDecimal("40.0000"), invoiceOpen(invoiceId))
        }

    @Test
    fun `an incoming-invoice cancellation waits for the ledger lock`() =
        scenario {
            val invoiceId = cancellableInvoice()
            val invoices = db.seed.repository<InvoiceRecordRepository>()
            val cancellation =
                InvoiceCancellationServiceImpl(
                    invoices,
                    InvoiceStornoResolver(invoices),
                    InvoiceAggregateLoader(invoices, InvoiceStornoResolver(invoices)),
                    db.seed.operationAuditor(),
                    db.seed.repository<Transactor>(),
                    db.seed.repository<DatabaseEngine>().writeLock,
                )

            val correction =
                whileLedgerHeld("the cancellation") {
                    cancellation.cancel(invoiceId, DocumentDto.CancelInvoiceRequestDto("Doppelt erfasst"), admin.id.toString())
                }

            assertEquals(BigDecimal("0.0000"), invoiceOpen(invoiceId))
            assertEquals(0, BigDecimal("-119.00").compareTo(BigDecimal(correction.taxInclusiveTotal!!)))
        }

    @Test
    fun `the reversal sweep waits for the ledger lock`() =
        scenario {
            val executor =
                ReversalJobExecutor(
                    ReversalProcessor(db.seed.repository<AllocationWriter>(), db.seed.repository<BankStatementRecordRepository>()),
                    db.seed.transactionAuditService(Json),
                    db.seed.repository<Transactor>(),
                    db.seed.repository<DatabaseEngine>().writeLock,
                )

            val result = whileLedgerHeld("the reversal sweep") { executor.execute("{}") }

            assertEquals("voided 0 allocations of returned debits", result)
        }

    @Test
    fun `an AR cancellation waits for the ledger lock, then cancels the original`() =
        appScenario { invoices ->
            val invoiceId = issuedSalesInvoice(invoices)

            val storno = whileLedgerHeld("the AR cancellation") { invoices.cancel(invoiceId, admin.id, "Doppelt erfasst") }

            val original = db.seed.salesInvoice(invoiceId)
            val credit = db.seed.salesInvoice(storno.id)
            assertEquals(SalesInvoiceStatus.CANCELLED, original.status)
            assertEquals(0, BigDecimal.ZERO.compareTo(original.totals.openAmount))
            assertEquals(SalesInvoiceStatus.ISSUED, credit.status)
            assertEquals(invoiceId, credit.precedingSalesInvoiceId)
        }

    @Test
    fun `an AR cancellation is refused when the invoice was cancelled while it waited`() =
        appScenario { invoices ->
            val invoiceId = issuedSalesInvoice(invoices)

            val failure =
                runCatching {
                    whileLedgerHeld(
                        "the AR cancellation",
                        whileHeld = { side -> side.update("UPDATE sales_invoice SET status = 'CANCELLED' WHERE id = $invoiceId") },
                    ) { invoices.cancel(invoiceId, admin.id, "Doppelt erfasst") }
                }.exceptionOrNull()

            assertRefused(PosErrorCode.SALES_INVOICE_NOT_CANCELLABLE, failure)
            val credits = db.sql.long("SELECT count(*) FROM sales_invoice WHERE preceding_sales_invoice_id = ?", invoiceId)
            assertEquals(0L, credits, "the refused cancellation wrote no Gutschrift")
        }

    @Test
    fun `a till settlement waits for the ledger lock, then clears the receivable`() =
        appScenario { invoices ->
            val receivable = issuedReceivable(invoices, "WAIT")

            whileLedgerHeld("the till settlement") { settle(invoices, receivable, "80.00") }

            assertEquals(0, BigDecimal.ZERO.compareTo(salesInvoiceOpen(receivable.invoiceId)))
            assertEquals(1, clearingBills(receivable.invoiceId), "one clearing bill was written")
        }

    @Test
    fun `a till settlement is refused when the receivable it waited for dropped below its amount`() =
        appScenario { invoices ->
            val receivable = issuedReceivable(invoices, "LOWER")

            val failure =
                runCatching {
                    whileLedgerHeld(
                        "the till settlement",
                        whileHeld = { side ->
                            side.update("UPDATE sales_invoice SET open_amount = 30.0000 WHERE id = ${receivable.invoiceId}")
                        },
                    ) { settle(invoices, receivable, "80.00") }
                }.exceptionOrNull()

            assertRefused(PosErrorCode.SALES_INVOICE_OVERPAYMENT, failure)
            assertEquals(0, clearingBills(receivable.invoiceId), "the refused settlement wrote no clearing bill")
        }

    @Test
    fun `two concurrent settlements of one receivable cannot overpay`() =
        appScenario { invoices ->
            val receivable = issuedReceivable(invoices, "RACE")

            val outcomes =
                coroutineScope {
                    (1..2)
                        .map { async(Dispatchers.IO) { runCatching { settle(invoices, receivable, "80.00") } } }
                        .map { withTimeout(60_000) { it.await() } }
                }

            assertEquals(1, outcomes.count { it.isSuccess }, "exactly one settlement clears the receivable: $outcomes")
            assertRefused(PosErrorCode.SALES_INVOICE_OVERPAYMENT, outcomes.single { it.isFailure }.exceptionOrNull())
            assertEquals(0, BigDecimal.ZERO.compareTo(salesInvoiceOpen(receivable.invoiceId)), "the residual is zero, not -80")
            assertEquals(1, clearingBills(receivable.invoiceId), "one clearing bill, one allocation")
        }

    private class Receivable(
        val invoiceId: Long,
        val cashTypeId: Long,
    )

    private val tillDevice = "ledger-lock-till"

    /** An ISSUED, fully-open 80.00 POS_RECEIVABLE invoice: a till bill on account, invoiced and issued (TSE disabled). */
    private suspend fun issuedReceivable(
        invoices: SalesInvoiceService,
        suffix: String,
    ): Receivable {
        val seed = db.seed
        val transfer = seed.receivablePaymentType("Transfer_$suffix")
        val cash = seed.paymentType("Cash_$suffix", isCash = true)
        val vat19 = seed.defaultVatRates().first()
        seed.deviceTerminal(tillDevice, "LEDGER-LOCK-TILL")
        val tws = seed.tableWithSession("LL_$suffix", owner = admin.id)
        val category = seed.category("LL Cat $suffix")
        val product =
            seed.createProduct(
                categoryId = category.id,
                productName = "LL Product $suffix",
                productNumber = "LL_$suffix",
                price = BigDecimal("80.0000"),
            )
        val itemId = seed.orderItem(tws.sessionId, product.id, "80.00", vat19)
        val billId =
            GlobalContext
                .get()
                .get<BillService>()
                .createBill(
                    employeeId = admin.id.toString(),
                    deviceId = tillDevice,
                    request =
                        BillDto.CreateBillRequestDto(
                            tableSessionId = tws.sessionId,
                            orderItems = listOf(itemId),
                            billAmount = "80.00",
                            tips = "0.00",
                            payments = listOf(PaymentDto.PaymentRequest("80.00", transfer)),
                        ),
                ).billId
        val buyer = InvoiceBuyer(name = "Catering Nord GmbH", street = "Hafenweg 3", zip = "20457", city = "Hamburg")
        val draftId = invoices.createFromBill(billId, buyer, createdBy = null).id
        invoices.issue(draftId, admin.id)
        return Receivable(draftId, cash.id)
    }

    private suspend fun settle(
        invoices: SalesInvoiceService,
        receivable: Receivable,
        amount: String,
    ) = invoices.settleAtTill(
        invoiceId = receivable.invoiceId,
        request = SalesInvoiceDto.SettleAtTillRequestDto(receivable.cashTypeId, amount),
        employeeId = admin.id,
        deviceId = tillDevice,
    )

    private fun salesInvoiceOpen(invoiceId: Long): BigDecimal? =
        db.seed
            .salesInvoice(invoiceId)
            .totals.openAmount

    private fun clearingBills(invoiceId: Long): Long = db.sql.long("SELECT count(*) FROM bill WHERE clears_sales_invoice_id = ?", invoiceId)

    private fun allocationRows(): Long = db.sql.long("SELECT count(*) FROM payment_allocation")

    /** A standalone 119.00 invoice, issued (outside any held lock). */
    private suspend fun issuedSalesInvoice(invoices: SalesInvoiceService): Long {
        val draft =
            invoices.createStandaloneAsDto(
                SalesInvoiceDto.CreateStandaloneRequestDto(
                    buyerName = "Musterfirma GmbH",
                    buyerStreet = "Industriestr. 5",
                    buyerZip = "10117",
                    buyerCity = "Berlin",
                    buyerCountry = "DE",
                    serviceDate = "2026-08-16T10:00:00",
                    lines =
                        listOf(
                            SalesInvoiceDto.StandaloneLineInputDto(
                                itemName = "Raummiete",
                                quantity = "1",
                                grossUnitPrice = "119.00",
                                vatRate = "19.00",
                            ),
                        ),
                ),
                createdBy = null,
            )
        invoices.issue(draft.id, admin.id)
        return draft.id
    }

    /**
     * Runs [write] while a side connection holds `pg_advisory_xact_lock(4004)`: it must be seen waiting on that key in
     * `pg_locks` (the poll fails when the write ends instead of waiting, or never queues), and complete once the side
     * connection commits. [whileHeld] runs on the side connection just before that commit, so its change becomes visible
     * exactly when the lock is released. Returns what [write] returned.
     */
    private suspend fun <T : Any> whileLedgerHeld(
        what: String,
        whileHeld: (Connection) -> Unit = {},
        write: suspend () -> T,
    ): T =
        coroutineScope {
            val side = holdLedgerLock()
            try {
                // The result is wrapped so a refused write does not cancel the test's own scope.
                val running = async(Dispatchers.IO) { runCatching { write() } }
                races.awaitLockWaiters(
                    1,
                    "$what on ALLOCATION_LEDGER ($ledgerLockId)",
                    "locktype = 'advisory' AND classid = ${ledgerLockId ushr 32} AND objid = ${ledgerLockId and 0xFFFFFFFFL} AND objsubid = 1",
                    running,
                )
                whileHeld(side)
                side.commit()
                withTimeout(30_000) { running.await() }.getOrThrow()
            } finally {
                if (!side.isClosed) {
                    runCatching { side.rollback() }
                    side.close()
                }
            }
        }

    private fun bankToInvoice(
        transactionId: Long,
        invoiceId: Long,
        amount: String,
    ) = AllocationDto.CreateRequestDto(
        sourceKind = "BANK_TRANSACTION",
        targetKind = "INVOICE",
        amount = amount,
        bankTransactionId = transactionId,
        invoiceId = invoiceId,
    )

    /** On the side connection: sets the entry's residual to [openAmount], as a competing allocation would have. */
    private fun lowerSource(
        transactionId: Long,
        openAmount: String,
    ): (Connection) -> Unit = { side -> side.update("UPDATE bank_statement_transaction SET open_amount = $openAmount WHERE id = $transactionId") }

    private fun Connection.update(sql: String) {
        prepareStatement(sql).use { it.executeUpdate() }
    }

    private fun invoiceOpen(invoiceId: Long): BigDecimal? =
        db.seed.read {
            db.seed
                .repository<InvoiceRecordRepository>()
                .findById(invoiceId)!!
                .openAmount
        }

    private fun assertRefused(
        code: PosErrorCode,
        failure: Throwable?,
    ) {
        val refusal = assertIs<PosException>(failure, "the waiting write must be refused on the state committed under the lock")
        assertEquals(code, refusal.code)
    }

    /** A side connection holding `pg_advisory_xact_lock(4004)` until it commits or rolls back. */
    private fun holdLedgerLock(): Connection {
        val sideConn = races.connect()
        sideConn.autoCommit = false
        sideConn
            .prepareStatement("SELECT pg_advisory_xact_lock($ledgerLockId)")
            .executeQuery()
            .use { it.next() }
        return sideConn
    }

    /** A 119.00 invoice on its own Beleg, unallocated and unpaid. */
    private fun cancellableInvoice(): Long {
        val number = "RE-LOCK-${System.nanoTime()}"
        val documents = ClosingDocuments(db.seed)
        val documentId =
            documents
                .create(
                    filename = "$number.pdf",
                    fileType = "INVOICE",
                    filePath = "/nonexistent/$number.pdf",
                    fileSize = 1024L,
                    uploadedAt = currentTimeStamp(),
                    uploadedBy = admin.id,
                    contentHash = "hash-${System.nanoTime()}",
                    mediaType = "application/pdf",
                ).id
        return documents
            .createInvoice(
                sourceDocumentId = documentId,
                invoiceNumber = number,
                issueDate = currentTimeStamp(),
                sellerName = "Metro AG",
                taxExclusiveTotal = BigDecimal("100.00"),
                taxTotal = BigDecimal("19.00"),
                taxInclusiveTotal = BigDecimal("119.00"),
            ).id
    }
}
