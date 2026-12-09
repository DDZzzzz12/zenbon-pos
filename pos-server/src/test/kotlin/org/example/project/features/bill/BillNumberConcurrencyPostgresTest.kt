package org.example.project.features.bill

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.datetime.LocalDateTime
import kotlinx.datetime.toJavaLocalDate
import org.example.project.core.domain.enums.bill.TipRecipient
import org.example.project.core.locks.AccountingLocks
import org.example.project.db.Isolation
import org.example.project.features.bill.data.repository.BillNumberSequenceRepositoryImpl
import org.example.project.features.bill.data.repository.BillRepositoryImpl
import org.example.project.features.bill.data.service.BillNumberAllocator
import org.example.project.features.bill.data.service.BillWriteConflict
import org.example.project.features.bill.domain.models.NewBill
import org.example.project.features.bill.domain.repository.BillRepository
import org.example.project.features.table.domain.repository.TableSessionRepository
import org.example.project.money.Decimal
import org.example.project.testutils.seed.TestDbScope
import org.example.project.utils.formatter.currentTimeStamp
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import java.time.format.DateTimeFormatter
import kotlin.test.assertEquals

/**
 * Parallel bills from one till must get distinct, contiguous numbers (real-TSE QA rt12, finding d:
 * five parallel bills → four 201s and one 500 on a duplicate `RE-260506-39`).
 *
 * Postgres only, on purpose: H2 ran the default suite on one connection and never contended, and its
 * advisory lock is a no-op, so a missing row lock — or the old `count(*)` — passed there. The month
 * starts empty, and two caller shapes interleave on it:
 * - the bill's (`BillServiceImpl.createBill`'s phase 1): [BillNumberAllocator.ensureSeeded] with no
 *   transaction open, then a REPEATABLE_READ transaction that has already READ (its snapshot is fixed
 *   before the number is drawn, which is what made the old count stale), [BillNumberAllocator.next],
 *   wrapped in the same [BillWriteConflict.retrying] the service uses;
 * - accounting's clearing bill (`SalesInvoiceServiceImpl`): no seed, a READ COMMITTED transaction,
 *   `BillRepository.generatedBillNumber` (which seeds inline when the month's row is missing), no
 *   retry, only the [BillWriteConflict.toConflictOrNull] translation.
 *
 * Each holds the transaction open a moment and inserts the bill (`BillRepository.insert`) under the
 * `bill_bill_number_unique` constraint.
 *
 * On TestDb (step 5 S4e): was `postgresTest` over an Exposed-created schema and Exposed's `dbQuery`; now the
 * fresh-install baseline and transactions of the native engine's transactor (its pool holds 4 connections, so the
 * eight writers also queue on the pool, which only lengthens the race).
 */
@Tag("testdb")
@DisplayName("Concurrent bill creation yields distinct, contiguous bill numbers on PostgreSQL")
class BillNumberConcurrencyPostgresTest {
    private lateinit var db: TestDbScope
    private lateinit var numbers: BillNumberAllocator
    private lateinit var repo: BillRepository
    private var sessionId = 0L

    @BeforeEach
    fun startDatabase() {
        db = TestDbScope.open()
        numbers = db.seed.repository()
        repo = db.seed.repository()
        sessionId = db.seed.tableWithSession("PAR1").sessionId
    }

    @AfterEach
    fun tearDown() = db.close()

    @Test
    fun `eight parallel bills get eight distinct numbers with no gap`() {
        val writers = 8
        val start = CompletableDeferred<Unit>()

        val issued =
            runBlocking {
                val calls =
                    (1..writers).map { n ->
                        async(Dispatchers.IO) {
                            start.await()
                            if (n % 2 == 0) issueAsAccounting() else issueAsBill(n)
                        }
                    }
                start.complete(Unit)
                withTimeout(120_000) { calls.awaitAll() }
            }

        val today = currentTimeStamp().date.toJavaLocalDate().format(DateTimeFormatter.ofPattern("yyMMdd"))
        assertEquals(writers, issued.toSet().size, "every bill number must be unique: ${issued.sorted()}")
        assertEquals(
            (0 until writers).map { "RE-$today-$it" },
            issued.sortedBy { it.substringAfterLast('-').toLong() },
            "the month's numbers must be contiguous — a hole is an audit question",
        )
        val stored = db.sql.strings("SELECT bill_number FROM bill").toSet()
        assertEquals(issued.toSet(), stored, "every issued number belongs to a committed bill")
    }

    /**
     * The clearing bill as `settleAtTill` runs it since accounting slice 7: `AccountingLocks.ALLOCATION_LEDGER` (4004)
     * first, then the month row, then the inline seed under `EcrLocks.BILL_NUMBER_SEED` on an empty month, while bills
     * seed and draw beside it holding no accounting key. The clearing writers queue on 4004 among themselves; the order
     * 4004 → month row → 3001 meets the bill's month row → 3001 without a cycle, so all eight finish with contiguous
     * numbers. Runs on a later month than the first case, so its month row starts missing too.
     */
    @Test
    fun `clearing bills holding the ledger key while they seed interleave with bills without a deadlock`() {
        val writers = 8
        val start = CompletableDeferred<Unit>()
        val month = LocalDateTime(2031, 2, 3, 12, 0)
        val engine = db.engine
        val inMonth = BillNumberAllocator(BillNumberSequenceRepositoryImpl(engine), engine, now = { month })
        val inMonthRepo = BillRepositoryImpl(engine, inMonth)

        val issued =
            runBlocking {
                val calls =
                    (1..writers).map { n ->
                        async(Dispatchers.IO) {
                            start.await()
                            if (n % 2 == 0) issueAsClearingBill(inMonthRepo) else issueAsBill(n, inMonth)
                        }
                    }
                start.complete(Unit)
                withTimeout(120_000) { calls.awaitAll() }
            }

        assertEquals(
            (0 until writers).map { "RE-310203-$it" },
            issued.sortedBy { it.substringAfterLast('-').toLong() },
            "unique and contiguous with the ledger key held by the clearing writers",
        )
    }

    private suspend fun issueAsClearingBill(bills: BillRepository): String =
        try {
            db.engine.transactor.run(write = true) {
                db.engine.writeLock.lock(AccountingLocks.ALLOCATION_LEDGER)
                val number = bills.generatedBillNumber()
                Thread.sleep(40)
                insertBill(number)
                number
            }
        } catch (e: Exception) {
            throw BillWriteConflict.toConflictOrNull(e) ?: e
        }

    private suspend fun issueAsBill(n: Int): String = issueAsBill(n, numbers)

    private suspend fun issueAsBill(
        n: Int,
        numbers: BillNumberAllocator,
    ): String =
        BillWriteConflict.retrying("parallel bill $n") {
            numbers.ensureSeeded()
            db.engine.transactor.run(write = true, isolation = Isolation.REPEATABLE_READ) {
                // Fix the snapshot BEFORE the number is drawn, as createBill does.
                repo.findRecord(-1L)
                val number = numbers.next()
                Thread.sleep(40) // keep the counter row locked while others queue
                insertBill(number)
                number
            }
        }

    private suspend fun issueAsAccounting(): String =
        try {
            db.engine.transactor.run(write = true) {
                val number = repo.generatedBillNumber()
                Thread.sleep(40)
                insertBill(number)
                number
            }
        } catch (e: Exception) {
            throw BillWriteConflict.toConflictOrNull(e) ?: e
        }

    /** A 1.00 bill [number] on the session, by its owner, started when the session started; inside the caller's transaction. */
    private fun insertBill(number: String) {
        val session = checkNotNull(db.seed.repository<TableSessionRepository>().findById(sessionId))
        repo.insert(
            NewBill(
                billNumber = number,
                employeeId = session.employeeId,
                tipRecipient = TipRecipient.EMPLOYEE,
                tableSessionId = sessionId,
                billAmount = Decimal.ONE,
                discountAmount = Decimal.ZERO,
                promotionAmount = Decimal.ZERO,
                paidAmount = Decimal.ONE,
                tips = Decimal.ZERO,
                startTime = session.startTime,
                endTime = currentTimeStamp(),
                isTraining = false,
                terminalId = null,
            ),
        )
    }
}
