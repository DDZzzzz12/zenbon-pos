package org.example.project.features.zBon

import ch.qos.logback.classic.Level
import ch.qos.logback.classic.Logger
import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.core.read.ListAppender
import io.ktor.client.HttpClient
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import org.example.project.core.config.IShopConfigurationManager
import org.example.project.core.config.ShopConfigurationManager
import org.example.project.core.domain.dto.kassenbuch.KassenbuchDto
import org.example.project.core.domain.dto.report.ZBonDto
import org.example.project.core.domain.enums.zBon.TipPayoutMethod
import org.example.project.core.error.PosErrorCode
import org.example.project.core.locks.FiscalLocks
import org.example.project.db.DatabaseEngine
import org.example.project.db.LockKey
import org.example.project.db.WriteLock
import org.example.project.features.bill.data.service.BillNumberTracker
import org.example.project.features.document.data.service.KassenbuchDocumentsImpl
import org.example.project.features.kassenbuch.domain.service.CashBookCloseService
import org.example.project.features.kassenbuch.domain.service.CashBookTransferService
import org.example.project.features.kassenbuch.domain.service.KassenbuchDocuments
import org.example.project.features.kassenbuch.domain.service.KassenbuchService
import org.example.project.features.table.data.repository.TableSessionRepositoryImpl
import org.example.project.features.table.domain.repository.TableSessionRepository
import org.example.project.features.zBon.data.service.ClosingEigenbelegForecast
import org.example.project.features.zBon.data.service.ClosingEigenbelegForecaster
import org.example.project.features.zBon.domain.service.ZBonService
import org.example.project.infrastructure.errors.PosException
import org.example.project.testutils.seed.SeededTippedDay
import org.example.project.testutils.seed.TestDbScope
import org.example.project.testutils.seed.closing.ClosingTippedDay
import org.example.project.testutils.seed.races.CashLedgerCase
import org.example.project.testutils.seed.races.HoldingDocuments
import org.example.project.testutils.seed.races.LedgerRaces
import org.example.project.testutils.seed.races.RaceDatabase
import org.example.project.testutils.testApp
import org.example.project.utils.errorHandling.TransactionRetry
import org.example.project.utils.formatter.currentTimeStamp
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.EnumSource
import org.koin.core.context.GlobalContext
import org.koin.dsl.module
import org.slf4j.LoggerFactory
import java.io.File
import java.math.BigDecimal
import java.nio.file.Files
import java.sql.Connection
import java.sql.SQLException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * The Z-Bon closing's locks on a real PostgreSQL: its `FiscalLocks.CASH_LEDGER` (advisory id 5000) against every
 * Kassenbuch writer, and the `r_table`/`table_session` row locks it takes after it. The advisory lock is a no-op
 * on H2 and SQLite, and row-lock order only matters where rows are really locked, so only here can either be
 * observed. Everything runs through the production service graph (`testApp` on a fresh Postgres database per
 * case), so the closing keeps being exercised unchanged when it moves to `Transactor` and records.
 *
 * Every wait is observed, not timed ([LedgerRaces]): `pg_locks` must show the expected transactions waiting,
 * ungranted, on advisory key `FiscalLocks.CASH_LEDGER.id`, or on the row-lock holder's transaction id.
 *
 * The closing takes `CASH_LEDGER` at session level on its own connection before its REPEATABLE READ transaction
 * begins (`WriteLock.withSessionLock`), so the snapshot of each of its attempts follows the lock; every Kassenbuch
 * writer takes the transaction-level lock of the same key. Both forms show in `pg_locks` alike.
 *
 * **Hold-point rule.** The races that hold the closing ([LedgerRaces.heldFirst]) hold it inside its locked
 * region: after `CASH_LEDGER`, before the commit. That is `recordEigenbeleg` of the daily Geldtransit's OUT leg
 * ([HoldingDocuments.Site.RECORD_EIGENBELEG]); the day has no count, no payout and no top-up, so it is the
 * closing's first Eigenbeleg. The closing renders its Eigenbelege before its locked transaction (lead ruling 6, (A″))
 * and only records them under it, so the hold is never on `renderEigenbeleg`, which runs with no lock held. A hold
 * outside the lock makes the waiter poll fail: that means the hold is misplaced, not that the case is wrong.
 *
 * The assertions on outcomes (numbers, balances, refusals, stamps) never name which writer went first.
 *
 * Every wait is bounded (see [LedgerRaces]): coroutine waits by `withTimeout`, lock waits of every session by the
 * database's `lock_timeout`, and each case by the class-level `@Timeout`, so a mutation fails a case, never hangs it.
 */
@Tag("testdb")
@Timeout(value = 120, unit = TimeUnit.SECONDS, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
@DisplayName("The Z-Bon closing's CASH_LEDGER and row locks (Postgres)")
class ZBonClosingPostgresTest {
    // ── CASH_LEDGER ────────────────────────────────────────────────────────────────────────────

    @Test
    fun `the closing waits while CASH_LEDGER is held elsewhere`() =
        scenario { _ ->
            races.withSideLock { release ->
                val closing = async(Dispatchers.IO) { runCatching { close() } }
                races.awaitWaiters(1, "the closing", closing)
                release()
                val outcome = withTimeout(LedgerRaces.COMPLETES_WITHIN_MS) { closing.await() }
                assertTrue(outcome.isSuccess, "the closing failed after the lock was released: ${outcome.exceptionOrNull()}")
            }
            assertEquals(1, zBonCount(), "the closing wrote one zbon")
        }

    /** A Kassenbuch writer that must wait while a closing holds `CASH_LEDGER`, and the rows its call adds. */
    enum class Writer(
        val headers: Int,
        val payouts: Int = 0,
        val closes: Int = 0,
    ) {
        CREATE_ENTRY(headers = 1),
        CREATE_TRANSFER(headers = 2),
        CLOSE_TRESOR(headers = 1, closes = 1),
        SETTLE_TIP_BANK_PAYROLL(headers = 0, payouts = 1),
        RECORD_CASH_COUNT(headers = 1),
    }

    @ParameterizedTest(name = "{0} waits while a closing is held inside its lock")
    @EnumSource(Writer::class)
    fun `while a closing is held inside its lock, every Kassenbuch writer waits`(writer: Writer) =
        scenario { client ->
            val call = prepare(writer, client)
            val zBonsBefore = zBonCount()
            val before = counts()
            val outcomes =
                races.heldFirst(
                    HoldingDocuments.Site.RECORD_EIGENBELEG,
                    first = { close() },
                    second = call,
                )
            outcomes.forEach { assertTrue(it.isSuccess, "$writer and the closing both succeed: $outcomes") }
            // The closing's locked transaction, held in its Geldtransit's OUT leg, runs REPEATABLE READ, on the very
            // backend that holds CASH_LEDGER (taken at session level before that transaction began).
            assertEquals(listOf("repeatable read"), docs.isolations.toList(), "the isolation of the closing's locked transaction")
            val held = docs.lockViews.single()
            assertEquals(listOf(held.backend), held.cashLedgerHolders, "CASH_LEDGER is granted to the backend of the closing's transaction")
            assertEquals(zBonsBefore + 1, zBonCount(), "the closing wrote one zbon")
            val closing = outcomes.first().getOrThrow() as ZBonDto.ZBonResponseDto
            val written = counts() - before
            assertEquals(
                CashLedgerCase.Counts(CLOSING_HEADERS + writer.headers, writer.payouts, writer.closes),
                written,
                "the closing (aggregate + two Geldtransit legs) and $writer each wrote their rows once",
            )
            assertClosingLockedItsEntries(closing.id)
        }

    /** Books what [writer] needs before the closing is held, and returns the writer's call. */
    private suspend fun prepare(
        writer: Writer,
        client: HttpClient,
    ): suspend () -> Any =
        when (writer) {
            Writer.CREATE_ENTRY -> {
                { kassenbuch().createEntry(admin(), DEVICE, deposit("5.00")) }
            }
            Writer.CREATE_TRANSFER -> {
                // Out of the Tresor: the closing's Geldtransit empties the Ladenkasse, so a transfer out of it
                // booked after the closing would be refused by its Kassenminus guard.
                { transfers().createTransfer(admin(), DEVICE, transfer(tresorId, ladenkasse(), BigDecimal("10.00"))) }
            }
            Writer.CLOSE_TRESOR -> {
                val counted = BigDecimal(closes().preview(tresorId).bookBalance) - BigDecimal.ONE
                return { closes().close(admin(), tresorId, counted) }
            }
            Writer.SETTLE_TIP_BANK_PAYROLL -> {
                // A settlement needs a closed Z-Bon with tips; the held closing then needs a new sale to close.
                val zBon = fixture.close(client)
                fixture.sell(SeededTippedDay.Sale("anna", "2.00"))
                return { kassenbuch().payOutEmployeeTip(admin(), DEVICE, zBon.id, tipPayout("1.00", TipPayoutMethod.BANK_PAYROLL)) }
            }
            Writer.RECORD_CASH_COUNT -> {
                val expected = BigDecimal(kassenbuch().getCashCountExpectation().expectedCash)
                return { kassenbuch().recordCashCount(admin(), DEVICE, KassenbuchDto.CashCountRequestDto((expected - BigDecimal.ONE).toPlainString())) }
            }
        }

    // ── races ──────────────────────────────────────────────────────────────────────────────────

    /** Which of the two queued writers Postgres grants `CASH_LEDGER` first (waiters are granted in queue order). */
    enum class Order { WRITER_FIRST, CLOSING_FIRST }

    /**
     * A deposit into the Ladenkasse queued behind a closing. The closing commits first and leaves the deposit unlocked
     * for the next closing, whose balance gate passes and which sweeps it. Never stranded: an unlocked entry
     * carrying a `zbon_id`, a locked one without the closing's, or a balance gate refusing the next closing. The
     * writer-first order is `a deposit queued ahead of a closing is locked into it`.
     */
    @Test
    fun `a Kassenbuch entry queued behind a closing lands in the next one`() =
        scenario { _ ->
            val outcomes = queued(Order.CLOSING_FIRST, writer = { kassenbuch().createEntry(admin(), DEVICE, deposit("5.00")) })
            outcomes.forEach { assertTrue(it.isSuccess, "the deposit and the closing both succeed: $outcomes") }
            val closing = closingOf(outcomes)
            val deposit = depositRow()

            // Behind the closing, the deposit can only be booked after it: unlocked, in no closing yet.
            assertFalse(deposit.locked, "a deposit booked after the closing is not locked into it (closing ${closing.id}): $deposit")
            assertNull(deposit.zBonId, "an unlocked deposit carries no closing: $deposit")
            val next = runCatching { close() }
            assertTrue(next.isSuccess, "the next closing's balance gate passes and it sweeps the deposit: ${next.exceptionOrNull()}")
            val swept = depositRow()
            assertTrue(swept.locked, "the next closing locked the deposit: $swept")
            assertEquals(next.getOrThrow().id, swept.zBonId, "the deposit is in the next closing: $swept")
            assertNoStrandedEntry()
            assertSeriesAndChain(rowsOf(ladenkasse()), rowsOf(ladenkasse()).size)
            assertClosingBalancesChain()
        }

    /**
     * A transfer of everything the drawer holds (its book balance plus the takings the closing has yet to book),
     * queued behind a closing whose Geldtransit moves the drawer to the Tresor. Both are guarded against a
     * Kassenminus; together they never overdraw the Ladenkasse: the closing's Geldtransit empties the drawer, so the
     * transfer behind it is refused. The writer-first order is `a transfer queued ahead of a closing …`.
     */
    @Test
    fun `a transfer out of the Ladenkasse queued behind a closing never overdraws it`() =
        scenario { _ ->
            val everything = availableCash(null)
            val outcomes = queued(Order.CLOSING_FIRST, writer = { transfers().createTransfer(admin(), DEVICE, transfer(ladenkasse(), tresorId, everything)) })
            val (closingOutcome, transferOutcome) = outcomes
            assertTrue(closingOutcome.isSuccess, "the closing succeeds: $outcomes")
            assertInsufficientCash(transferOutcome.exceptionOrNull())

            val rows = rowsOf(ladenkasse())
            assertTrue(rows.last().balance.signum() >= 0, "the Ladenkasse ends at or above zero: $rows")
            assertTrue(availableCash(null).signum() >= 0, "the drawer never goes below zero: ${availableCash(null)} — $rows")
            assertSeriesAndChain(rows, rows.size)
            assertSeriesAndChain(rowsOf(tresorId), rowsOf(tresorId).size)
            assertClosingBalancesChain()
        }

    /**
     * A closing whose Geldtransit pays into the Tresor, with a Kassensturz of the Tresor queued behind it. The
     * close's `book_balance` equals the balance of the entries it locked. The writer-first order is
     * `a Tresor close queued ahead of a closing …`.
     */
    @Test
    fun `a close of the Tresor queued behind a closing's Geldtransit into it`() =
        scenario { _ ->
            val counted = BigDecimal(closes().preview(tresorId).bookBalance) - BigDecimal.ONE
            val outcomes = queued(Order.CLOSING_FIRST, writer = { closes().close(admin(), tresorId, counted) })
            outcomes.forEach { assertTrue(it.isSuccess, "the closing and the close both succeed: $outcomes") }
            assertCloseMatchesLockedEntries(counted)
            assertSeriesAndChain(rowsOf(ladenkasse()), rowsOf(ladenkasse()).size)
        }

    // ── a writer queued ahead of a closing: the closing's snapshot follows its CASH_LEDGER lock ──────────

    /*
     * The three cases below were pinned on the start code as a defect (Task 2 finding). The closing runs REPEATABLE
     * READ, and its first statement used to be `pg_advisory_xact_lock(CASH_LEDGER)`. Postgres takes a REPEATABLE READ
     * snapshot when the first statement STARTS, that is before the lock was granted, so a Kassenbuch writer that held
     * the lock ahead of the closing and committed while the closing waited was invisible to the whole closing, which
     * then numbered, chained and guarded its own entries off the stale snapshot (duplicate Beleg-Nr, stale balances, a
     * Kassenminus missed).
     *
     * The closing now takes CASH_LEDGER at session level before its REPEATABLE READ transaction begins (lead ruling,
     * Task 2b), so its snapshot follows the writer's commit. Each case asserts what the same writer followed by a
     * closing, in sequence, writes. Rows are pinned as `<Beleg-Nr suffix> <total> =<current_balance> <locked|open>
     * <Z-Nr|->`; each case also asserts the general invariants: no stranded entry, every book one consecutive series
     * with a chained balance, and every closing's balances chained to its book.
     */

    /**
     * A 5.00 deposit queued ahead of a closing. The closing sees it: Z1 numbers its aggregate `0003` after the deposit's
     * `0002`, chains it off 105.00, locks the deposit, its Geldtransit moves the drawer's whole 128.00, and its
     * `cash_revenue` is 128.00. The next closing has nothing left to close. (On the start code: the duplicate `0002`
     * off 100.00, a Geldtransit of 123.00, and the deposit left for Z2, whose aggregate chained over it.)
     */
    @Test
    fun `a deposit queued ahead of a closing is locked into it`() =
        scenario { _ ->
            val outcomes = queued(Order.WRITER_FIRST, writer = { kassenbuch().createEntry(admin(), DEVICE, deposit("5.00")) })
            outcomes.forEach { assertTrue(it.isSuccess, "the deposit and the closing both succeed: $outcomes") }
            assertEquals(
                listOf("0001 100.00 =100.00 locked 1", "0002 5.00 =105.00 locked 1", "0003 23.00 =128.00 locked 1", "0004 -128.00 =0.00 locked 1"),
                book(ladenkasse()),
                "the closing numbered and chained after the deposit and locked it",
            )
            assertDecimal(BigDecimal("128.00"), zBonColumn(1, "cash_revenue"), "Z1's cash revenue includes the deposit")
            assertNoStrandedEntry()
            assertSeriesAndChain(rowsOf(ladenkasse()), 4)
            assertClosingBalancesChain()

            assertNothingToClose(runCatching { close() }.exceptionOrNull())
        }

    /**
     * A transfer of everything the drawer holds (123.00: book 100.00 + takings 23.00), queued ahead of a closing. The
     * closing sees it: its aggregate `0003 23.00` chains off the transfer's -23.00, it locks the transfer's leg, and its
     * Geldtransit has nothing to move, so the Ladenkasse is never overdrawn. (On the start code: the transfer's leg left
     * unlocked, a duplicate `0002`, and a second 123.00 moved by the Geldtransit, overdrawing the drawer by 123.00.)
     */
    @Test
    fun `a transfer queued ahead of a closing leaves its Geldtransit nothing to move`() =
        scenario { _ ->
            val everything = availableCash(null)
            assertDecimal(BigDecimal("123.00"), everything, "the drawer holds book 100.00 + takings 23.00")
            val outcomes = queued(Order.WRITER_FIRST, writer = { transfers().createTransfer(admin(), DEVICE, transfer(ladenkasse(), tresorId, everything)) })
            outcomes.forEach { assertTrue(it.isSuccess, "the transfer and the closing both succeed: $outcomes") }
            assertEquals(
                listOf("0001 100.00 =100.00 locked 1", "0002 -123.00 =-23.00 locked 1", "0003 23.00 =0.00 locked 1"),
                book(ladenkasse()),
                "the closing locked the transfer's leg and chained after it; no Geldtransit from an empty drawer",
            )
            val rows = rowsOf(ladenkasse())
            assertDecimal(BigDecimal.ZERO, rows.fold(BigDecimal.ZERO) { sum, row -> sum + row.total }, "the Ladenkasse's entries sum to 0.00")
            assertTrue(availableCash(null).signum() >= 0, "the drawer never goes below zero: ${availableCash(null)} — $rows")
            assertEquals(
                listOf("0001 50.00 =50.00 open -", "0002 123.00 =173.00 open -"),
                book(tresorId),
                "the Tresor received the transfer once",
            )
            assertNoStrandedEntry()
            assertSeriesAndChain(rows, 3)
            assertSeriesAndChain(rowsOf(tresorId), 2)
            assertClosingBalancesChain()
        }

    /**
     * A Kassensturz of the Tresor (counted one below the book) queued ahead of a closing whose Geldtransit pays into the
     * Tresor. The close books `0002 -1.00 =49.00` and locks the Tresor; the closing's IN leg then follows it as
     * `0003 123.00 =172.00`. (On the start code: the IN leg duplicated `0002` and chained off 50.00.)
     */
    @Test
    fun `a Tresor close queued ahead of a closing is numbered and chained on by its Geldtransit`() =
        scenario { _ ->
            val counted = BigDecimal(closes().preview(tresorId).bookBalance) - BigDecimal.ONE
            val outcomes = queued(Order.WRITER_FIRST, writer = { closes().close(admin(), tresorId, counted) })
            outcomes.forEach { assertTrue(it.isSuccess, "the close and the closing both succeed: $outcomes") }
            assertEquals(
                listOf("0001 50.00 =50.00 locked -", "0002 -1.00 =49.00 locked -", "0003 123.00 =172.00 open -"),
                book(tresorId),
                "the closing's IN leg follows the close's difference entry",
            )
            assertCloseMatchesLockedEntries(counted)
            assertEquals(
                listOf("0001 100.00 =100.00 locked 1", "0002 23.00 =123.00 locked 1", "0003 -123.00 =0.00 locked 1"),
                book(ladenkasse()),
                "the Ladenkasse side of the closing is unaffected",
            )
            assertNoStrandedEntry()
            assertSeriesAndChain(rowsOf(ladenkasse()), 3)
            assertClosingBalancesChain()
        }

    // ── the session lock's exits ───────────────────────────────────────────────────────────────────

    /**
     * A closing that fails inside its locked transaction (its Geldtransit's Eigenbeleg throws) releases its session
     * lock: no session holds or waits for `CASH_LEDGER` afterwards, and a Kassenbuch writer books at once.
     */
    @Test
    fun `the session lock is released after a failed closing`() =
        scenario { _ ->
            docs.failNext(HoldingDocuments.Site.RECORD_EIGENBELEG)
            val failed = runCatching { close() }
            assertTrue(failed.isFailure, "the injected failure fails the closing: $failed")
            assertEquals(0, zBonCount(), "the failed closing wrote no zbon")
            assertEquals(emptyList(), cashLedgerLocks(), "no session holds or waits for CASH_LEDGER after the failure")
            assertWriterBooksAtOnce()
        }

    /**
     * A closing cancelled while it waits for `CASH_LEDGER` (a side transaction holds it) stops waiting and holds
     * nothing: only the side session is left on the key, and once the side lets go nothing is.
     */
    @Test
    fun `cancelled while waiting for the session lock leaves no lock held`() =
        scenario { _ ->
            races.withSideLock { release ->
                val closing = async(Dispatchers.IO) { close() }
                races.awaitWaiters(1, "the closing")
                withTimeout(LedgerRaces.COMPLETES_WITHIN_MS) { closing.cancelAndJoin() }
                assertEquals(listOf("granted"), cashLedgerLocks().map { it.substringAfter(' ') }, "only the side session is left on the key")
                release()
            }
            assertEquals(emptyList(), cashLedgerLocks(), "nothing holds CASH_LEDGER once the side lets go")
            assertEquals(0, zBonCount(), "the cancelled closing wrote no zbon")
            assertWriterBooksAtOnce()
        }

    /**
     * Lead ruling Q2 (b), on the real session lock: the request is cancelled while the closing is held inside its
     * locked REPEATABLE READ transaction (its Geldtransit's Eigenbelege, under `CASH_LEDGER`). A started attempt runs
     * to its commit under `NonCancellable`; leaving the session lock then resumes into the cancelled caller (the unlock
     * changes dispatcher) and throws, and the closing goes on because it committed. Outcome as for an uncancelled
     * closing: one `zbon`, the Geldtransit's Ladenkasse leg signed (TSE disabled: `DISABLED`, never left `PENDING`),
     * `CREATE_REPORT` SUCCESS, and no lock left held.
     */
    @Test
    fun `cancelled inside its locked transaction, the closing commits, signs its legs and is audited SUCCESS`() =
        scenario { _ ->
            val hold = docs.holdNext(HoldingDocuments.Site.RECORD_EIGENBELEG)
            coroutineScope {
                val closing = async(Dispatchers.IO) { close() }
                withTimeout(LedgerRaces.COMPLETES_WITHIN_MS) { hold.entered.await() }
                closing.cancel()
                hold.release.complete(Unit)
                withTimeout(LedgerRaces.COMPLETES_WITHIN_MS) { closing.join() }
            }
            assertEquals(1, zBonCount(), "the closing committed")
            assertEquals(listOf("CASH_TRANSFER_OUT DISABLED"), geldtransitLegs(), "the Geldtransit's Ladenkasse leg was signed, not left PENDING")
            assertEquals(listOf("CREATE_REPORT Success"), closingAudits(), "CREATE_REPORT is audited SUCCESS")
            assertEquals(emptyList(), cashLedgerLocks(), "no session holds CASH_LEDGER afterwards")
            assertWriterBooksAtOnce()
        }

    /**
     * The request is cancelled once the closing holds its session lock and before its first attempt begins: nothing
     * is written (no `zbon`, no Kassenbuch entry, no Eigenbeleg row), no identity value is consumed (the next closing is
     * `zbon_id` 1 and its aggregate takes the next Kassenbuch id), `CREATE_REPORT` is audited FAILED, and the lock is
     * released. Lead ruling 6 (A″): the Geldtransit's two Eigenbelege were rendered before the lock was taken, so their
     * files are left in the storage with no row (ruling Q6 (a)).
     */
    @Test
    fun `cancelled before its first attempt, the closing writes nothing, burns no id and is audited FAILED`() =
        scenario { _ ->
            val headersBefore = counts().headers
            val documentsBefore = c.count("documents")
            val filesBefore = docRoot.walk().count { it.isFile }
            val lastHeaderId = db.sql.long("SELECT MAX(id) FROM kassenbuch_header")
            val outcome =
                coroutineScope {
                    lateinit var closing: kotlinx.coroutines.Deferred<ZBonDto.ZBonResponseDto>
                    sessionLockGranted = { closing.cancel() }
                    closing = async(Dispatchers.IO, start = kotlinx.coroutines.CoroutineStart.LAZY) { close() }
                    closing.start()
                    withTimeout(LedgerRaces.COMPLETES_WITHIN_MS) { runCatching { closing.await() } }
                }
            assertTrue(outcome.exceptionOrNull() is kotlinx.coroutines.CancellationException, "the closing ended cancelled: $outcome")
            assertNull(sessionLockGranted, "the hook fired inside the session lock")
            assertEquals(0, zBonCount(), "no zbon")
            assertEquals(headersBefore, counts().headers, "no Kassenbuch entry")
            assertEquals(documentsBefore, c.count("documents"), "no document row")
            assertEquals(filesBefore + 2, docRoot.walk().count { it.isFile }, "the two Eigenbelege rendered before the lock, with no row")
            val audit = closingAudits().single()
            assertTrue(audit.startsWith("CREATE_REPORT ERROR: ") && "Cancel" in audit, "CREATE_REPORT is audited FAILED, naming the cancellation: $audit")
            assertEquals(emptyList(), cashLedgerLocks(), "no session holds CASH_LEDGER afterwards")

            val next = close()
            assertEquals(1L, next.id, "the next closing is zbon_id 1: the cancelled one consumed none")
            val aggregateId = db.sql.long("SELECT id FROM kassenbuch_header WHERE is_zbon_aggregate = TRUE")
            assertEquals(lastHeaderId + 1, aggregateId, "the next closing's aggregate takes the next Kassenbuch id")
        }

    /**
     * Lead ruling 6 (A″) on a real sequence: a side writer books a deposit into the Ladenkasse while the closing renders
     * its first Eigenbeleg (no lock held then). The bind sees the deposit before its first insert and restarts; the
     * second attempt commits. Afterwards the `kassenbuch_header` and `documents` sequences stand at `MAX(id)`: the
     * superseded attempt consumed no sequence value, so no `KB-` BON_ID is skipped.
     */
    @Test
    fun `a superseded closing burns no sequence value`() =
        scenario { _ ->
            val tables = listOf("kassenbuch_header" to "id", "documents" to "id", "zbon" to "zbon_id")
            val before = tables.associateWith { (table, id) -> sequenceGap(table, id) }
            docs.beforeRender = { kassenbuch().createEntry(admin(), DEVICE, deposit("1.00")) }
            val closing = close()
            assertEquals(1L, closing.zbonNummer)
            assertEquals(4, forecasts.get(), "two pre-checks, two binds: one restart")
            tables.forEach { key -> assertEquals(before.getValue(key), sequenceGap(key.first, key.second), "${key.first}: no sequence value burned") }
        }

    /**
     * The pre-check's forecast and the render run outside the closing's lock: `pg_locks` shows no session on
     * `CASH_LEDGER` while either runs (the first forecast is the pre-check; the bind's forecast runs under the lock).
     */
    @Test
    fun `the pre-check and the render hold no advisory lock`() =
        scenario { _ ->
            val seen = mutableListOf<String>()
            precheckHook = { seen += "pre-check ${cashLedgerLocks()}" }
            docs.beforeRender = { seen += "render ${cashLedgerLocks()}" }
            close()
            assertEquals(listOf("pre-check []", "render []"), seen)
        }

    /**
     * How many values of [table]'s id sequence were consumed by rows that do not exist: `last_value` less the row count.
     * Nothing in these cases deletes a row of the three tables, so the figure moves only when an insert rolls back,
     * wherever the hole sits.
     */
    private fun sequenceGap(
        table: String,
        id: String = "id",
    ): Long {
        val max = db.sql.long("SELECT COUNT(*) FROM $table")
        val last =
            db.sql.long("SELECT COALESCE(last_value, 0) FROM pg_sequences WHERE schemaname || '.' || sequencename = pg_get_serial_sequence('$table', '$id')")
        return last - max
    }

    /** The closing's Geldtransit Ladenkasse legs as `<entry type> <signing status>`, by id. */
    private fun geldtransitLegs(): List<String> =
        db.sql
            .rows(
                "SELECT entry_type, tse_signing_status FROM kassenbuch_header WHERE cash_book_id = ? " +
                    "AND entry_type = 'CASH_TRANSFER_OUT' AND zbon_id IS NOT NULL ORDER BY id",
                ladenkasse(),
            ).map { "${it["entry_type"]} ${it["tse_signing_status"]}" }

    /** The `CREATE_REPORT` audit rows as `<operation> <reason>`, by id. */
    private fun closingAudits(): List<String> =
        db.sql
            .rows("SELECT operation, reason FROM transaction_audit_log WHERE operation = 'CREATE_REPORT' ORDER BY id")
            .map { "${it["operation"]} ${it["reason"]}" }

    /** Every session's lock on `CASH_LEDGER` in this case's database, as `<pid> granted|waiting`. */
    private fun cashLedgerLocks(): List<String> {
        val key = FiscalLocks.CASH_LEDGER.id
        return races.connect().use { c ->
            c.createStatement().use { st ->
                st
                    .executeQuery(
                        "SELECT pid, granted FROM pg_locks WHERE locktype = 'advisory' AND classid = ${key ushr 32} " +
                            "AND objid = ${key and 0xFFFFFFFFL} AND objsubid = 1 " +
                            "AND database = (SELECT oid FROM pg_database WHERE datname = current_database()) ORDER BY pid",
                    ).use { rs -> buildList { while (rs.next()) add("${rs.getInt(1)} ${if (rs.getBoolean(2)) "granted" else "waiting"}") } }
            }
        }
    }

    /** A deposit books within [WRITER_AT_ONCE_MS]: nothing is left holding `CASH_LEDGER`. */
    private suspend fun assertWriterBooksAtOnce() =
        coroutineScope {
            val writer = async(Dispatchers.IO) { runCatching { kassenbuch().createEntry(admin(), DEVICE, deposit("5.00")) } }
            val outcome = withTimeoutOrNull(WRITER_AT_ONCE_MS) { writer.await() }
            assertNotNull(outcome, "a Kassenbuch writer waited: something still holds CASH_LEDGER")
            assertTrue(outcome.isSuccess, "the deposit is booked: ${outcome.exceptionOrNull()}")
        }

    /** Book [cashBookId] in id order as `<Beleg-Nr suffix> <total> =<balance> <locked|open> <Z-Nr|->`, money at scale 2. */
    private fun book(cashBookId: Long): List<String> {
        val nummern =
            db.sql.rows("SELECT zbon_id, zbon_nummer FROM zbon").associate {
                (it["zbon_id"] as Number).toLong() to
                    (it["zbon_nummer"] as Number).toLong()
            }
        return rowsOf(cashBookId).map { row ->
            val money = { v: BigDecimal -> v.setScale(2, java.math.RoundingMode.UNNECESSARY).toPlainString() }
            "${row.belegNr.substringAfterLast('-')} ${money(row.total)} =${money(row.balance)} " +
                "${if (row.locked) "locked" else "open"} ${row.zBonId?.let { nummern.getValue(it) } ?: "-"}"
        }
    }

    /** Column [column] of the closing numbered [zbonNummer]. */
    private fun zBonColumn(
        zbonNummer: Long,
        column: String,
    ): BigDecimal =
        db.sql
            .rows("SELECT $column FROM zbon WHERE zbon_nummer = ?", zbonNummer)
            .single()
            .values
            .single() as BigDecimal

    /** [writer] and a closing queued behind a side lock in [order]; the outcomes in queue order. */
    private suspend fun queued(
        order: Order,
        writer: suspend () -> Any,
    ): List<Result<Any>> =
        when (order) {
            Order.WRITER_FIRST -> races.queuedTogether(writer) { close() }
            Order.CLOSING_FIRST -> races.queuedTogether({ close() }, writer)
        }

    private fun closingOf(outcomes: List<Result<Any>>): ZBonDto.ZBonResponseDto = outcomes.mapNotNull { it.getOrNull() as? ZBonDto.ZBonResponseDto }.single()

    // ── row locks ──────────────────────────────────────────────────────────────────────────────

    /**
     * Two RESERVED tables without a session, A < B by id, the heap order forced to B, A (A's row is updated last, so
     * its new tuple version sits after B's). A side transaction locks A the way a table transfer's first `lockRow`
     * does; the closing starts; then the side locks B, as a transfer locking both in ascending order would.
     *
     * The closing locks its candidate tables one by one in ascending id order (Decision 9), so it waits on A holding
     * no table row (a `NOWAIT` probe finds B free), the side's lock of B is granted at once and commits, and nothing
     * deadlocks: `pg_stat_database.deadlocks` is unchanged and no retry names a deadlock. The side's committed write
     * of A follows the closing's REPEATABLE READ snapshot, so the closing's attempt fails its row lock of A with a
     * serialization failure and is retried, and the retry commits one zbon with both tables FREE.
     *
     * It replaces the base probe `base - the closing's multi-row FOR UPDATE follows heap order`, which showed the old
     * multi-row `FOR UPDATE` holding B while waiting on A and losing a deadlock to the side.
     */
    @Test
    fun `the closing locks its tables in ascending id order`() =
        scenario { _ ->
            val a = db.seed.table("PA").id
            val b = db.seed.table("PB").id
            assertTrue(a < b, "A < B by id")
            races.connect().use { setup ->
                setup.createStatement().use { st ->
                    st.executeUpdate("UPDATE r_table SET table_status = 'RESERVED' WHERE table_id = $b")
                    st.executeUpdate("UPDATE r_table SET table_status = 'RESERVED' WHERE table_id = $a")
                }
                assertEquals(listOf(b, a), longs(setup, "SELECT table_id FROM r_table WHERE table_id IN ($a, $b) ORDER BY ctid"), "heap order B, A")
            }
            val deadlocksBefore = deadlocks()
            retries.start()

            coroutineScope {
                races.connect().use { side ->
                    side.autoCommit = false
                    try {
                        side.createStatement().use { it.executeUpdate("UPDATE r_table SET table_status = table_status WHERE table_id = $a") }
                        val sideXid = xidOf(side)

                        val closing = async(Dispatchers.IO) { runCatching<Any> { close() } }
                        races.awaitLockWaiters(1, "the closing on table A's row", "locktype = 'transactionid' AND transactionid = '$sideXid'::xid", closing)
                        assertFalse(rowLocked("r_table", "table_id", b), "the closing holds no lock on table B while it waits on A")

                        val sideLocksB =
                            async(Dispatchers.IO) {
                                runCatching {
                                    side.createStatement().use {
                                        it.executeUpdate(
                                            "UPDATE r_table SET table_status = table_status WHERE table_id = $b",
                                        )
                                    }
                                }
                            }
                        val sideOutcome = withTimeout(LedgerRaces.COMPLETES_WITHIN_MS) { sideLocksB.await() }
                        assertTrue(sideOutcome.isSuccess, "the side's lock of B is granted at once: ${sideOutcome.exceptionOrNull()}")
                        side.commit()

                        val outcome = withTimeout(LedgerRaces.COMPLETES_WITHIN_MS) { closing.await() }
                        assertTrue(outcome.isSuccess, "the closing commits once the side is done: ${outcome.exceptionOrNull()}")
                    } finally {
                        if (!side.isClosed && !side.autoCommit) runCatching { side.rollback() }
                    }
                }
            }
            val retried = retries.messages()
            assertTrue(retried.none { "deadlock detected" in it }, "no attempt of the closing was a deadlock victim: $retried")
            assertEquals(1, retried.size, "the side's committed write fails the first attempt's row lock of A once, and it is retried once: $retried")
            assertEquals(deadlocksBefore, settledDeadlocks(), "Postgres detected no deadlock")
            assertEquals(1, zBonCount(), "the closing wrote one zbon")
            assertEquals(listOf("FREE", "FREE"), tableStatuses(a, b), "the closing freed both tables")
        }

    /**
     * The closing takes its session row locks only after every candidate table's. Two item-less open sessions and a
     * RESERVED table; the session repository's `lockRow` is held, at its first call, on a latch. While it is held, a
     * `NOWAIT` probe finds every candidate table's row (every table pointing at a session or not FREE, read before
     * the closing) locked by the closing, and neither session's row locked yet. Row locks show in `pg_locks` only
     * while another transaction waits on them, so the probe is how a held one is observed. Once released, the
     * closing ends both sessions and frees every table.
     */
    @Test
    fun `the closing's session locks come after its table locks`() =
        scenario { _ ->
            val first = db.seed.tableWithSession("PS1")
            val second = db.seed.tableWithSession("PS2")
            val reserved = db.seed.table("PSR").id
            races.connect().use { c -> c.createStatement().use { it.executeUpdate("UPDATE r_table SET table_status = 'RESERVED' WHERE table_id = $reserved") } }
            val candidates =
                races.connect().use { c ->
                    longs(c, "SELECT table_id FROM r_table WHERE current_table_session_id IS NOT NULL OR table_status <> 'FREE' ORDER BY table_id")
                }
            assertTrue(candidates.containsAll(listOf(first.tableId, second.tableId, reserved)), "candidates: $candidates")
            val sessionIds = listOf(first.sessionId, second.sessionId)
            val hold = koin<TableSessionRepository>() as HeldSessionLocks
            hold.arm()

            coroutineScope {
                try {
                    val closing = async(Dispatchers.IO) { runCatching<Any> { close() } }
                    assertTrue(withContext(Dispatchers.IO) { hold.awaitReached() }, "the closing reached its first session row lock")
                    candidates.forEach { assertTrue(rowLocked("r_table", "table_id", it), "the closing holds table $it's row before any session's") }
                    sessionIds.forEach { assertFalse(rowLocked("table_session", "table_session_id", it), "session $it's row is not locked yet") }
                    hold.release()

                    val outcome = withTimeout(LedgerRaces.COMPLETES_WITHIN_MS) { closing.await() }
                    assertTrue(outcome.isSuccess, "the closing completes once released: ${outcome.exceptionOrNull()}")
                } finally {
                    hold.release()
                }
            }
            races.connect().use { c ->
                assertEquals(
                    listOf(1L, 1L),
                    longs(
                        c,
                        "SELECT CASE WHEN completed THEN 1 ELSE 0 END FROM table_session " +
                            "WHERE table_session_id IN (${sessionIds.joinToString()}) ORDER BY table_session_id",
                    ),
                    "both item-less sessions are ended",
                )
            }
            assertTrue(tableStatuses(*candidates.toLongArray()).all { it == "FREE" }, "every candidate table is FREE")
        }

    /**
     * The closing locks its tables before its sessions. A side transaction holds the row lock of an item-less open
     * session; the closing, which locks the session's table and then the open sessions, is seen waiting on that
     * session, and a `NOWAIT` probe finds the table's row already locked by it. A closing that locked the sessions
     * first would wait on the session holding no table lock, and the probe would find the table free. Once the
     * side lets go, the closing ends the session and frees the table, as Z10(d) pins on H2.
     */
    @Test
    fun `the closing's session FOR UPDATE comes after its table FOR UPDATE`() =
        scenario { _ ->
            val tws = db.seed.tableWithSession("PS")
            val table = tws.tableId
            val session = tws.sessionId

            coroutineScope {
                races.connect().use { side ->
                    side.autoCommit = false
                    side.createStatement().use { it.executeUpdate("UPDATE table_session SET completed = completed WHERE table_session_id = $session") }
                    val sideXid = xidOf(side)

                    val closing = async(Dispatchers.IO) { runCatching<Any> { close() } }
                    races.awaitLockWaiters(1, "the closing on the session's row", "locktype = 'transactionid' AND transactionid = '$sideXid'::xid", closing)
                    assertTrue(rowLocked("r_table", "table_id", table), "the closing holds the session's table row while it waits on the session")
                    side.rollback()

                    val outcome = withTimeout(LedgerRaces.COMPLETES_WITHIN_MS) { closing.await() }
                    assertTrue(outcome.isSuccess, "the closing completes once the session is free: ${outcome.exceptionOrNull()}")
                }
            }
            races.connect().use { c ->
                assertEquals(
                    listOf(1L),
                    longs(c, "SELECT CASE WHEN completed THEN 1 ELSE 0 END FROM table_session WHERE table_session_id = $session"),
                    "the item-less session is ended",
                )
            }
            assertEquals(listOf("FREE"), tableStatuses(table), "its table is FREE")
        }

    /** The current transaction id of [connection], as text castable to `xid` (what `pg_locks.transactionid` holds). */
    private fun xidOf(connection: Connection): String =
        connection.createStatement().use { st -> st.executeQuery("SELECT pg_current_xact_id()::xid::text").use { rs -> rs.next().let { rs.getString(1) } } }

    /** Whether another transaction holds a row lock on [table]'s row [id]: a `FOR UPDATE NOWAIT` probe fails `55P03`. */
    private fun rowLocked(
        table: String,
        idColumn: String,
        id: Long,
    ): Boolean =
        races.connect().use { probe ->
            probe.autoCommit = false
            try {
                probe.createStatement().use { it.executeQuery("SELECT 1 FROM $table WHERE $idColumn = $id FOR UPDATE NOWAIT").use { rs -> rs.next() } }
                false
            } catch (e: SQLException) {
                assertEquals("55P03", e.sqlState, "the probe fails only for a held lock: $e")
                true
            } finally {
                probe.rollback()
            }
        }

    /** `pg_stat_database.deadlocks` of this case's database, re-read (not the backend's cached stats snapshot). */
    private fun deadlocks(): Long =
        races.connect().use { c ->
            c.createStatement().use { it.execute("SELECT pg_stat_clear_snapshot()") }
            longs(c, "SELECT deadlocks FROM pg_stat_database WHERE datname = current_database()").single()
        }

    /**
     * [deadlocks] once a deadlock counted by any backend of this case must have been flushed: the most it reads while
     * polling, for at most [DEADLOCK_FLUSH_MS] (a backend reports its counters lazily, an idle one within ten seconds).
     *
     * It stops early once [backendsFlushed]: every backend that existed when the race ended has exited (a backend
     * flushes its counters before it leaves `pg_stat_activity`) or has idled past the flush interval. To get there
     * fast it evicts the app's idle pool connections first, which only costs the next query a reconnect. Called after
     * the race has ended, so a backend started after [settledDeadlocks] began cannot hold a count from it.
     */
    private suspend fun settledDeadlocks(): Long {
        val raceOver =
            races.connect().use { c ->
                c.createStatement().use { st ->
                    st.executeQuery("SELECT clock_timestamp()").use { rs ->
                        rs.next()
                        rs.getTimestamp(1)
                    }
                }
            }
        database.evictPooledConnections()
        var seen = deadlocks()
        val until = System.currentTimeMillis() + DEADLOCK_FLUSH_MS
        while (System.currentTimeMillis() < until) {
            if (backendsFlushed(raceOver)) return maxOf(seen, deadlocks())
            delay(250)
            seen = maxOf(seen, deadlocks())
        }
        return seen
    }

    /**
     * Whether no client backend of this case's database other than the caller's can still hold an unflushed counter
     * from the race: each one either started after [raceOver] or has been idle for longer than Postgres's ten-second
     * idle stats flush ([IDLE_FLUSH_SECONDS]). A backend that has exited is gone from `pg_stat_activity`.
     */
    private fun backendsFlushed(raceOver: java.sql.Timestamp): Boolean =
        races.connect().use { c ->
            c.createStatement().use { it.execute("SELECT pg_stat_clear_snapshot()") }
            c
                .prepareStatement(
                    """
                    SELECT count(*) FROM pg_stat_activity
                    WHERE datname = current_database() AND pid <> pg_backend_pid() AND backend_type = 'client backend'
                      AND backend_start <= ?
                      AND NOT (state = 'idle' AND state_change < clock_timestamp() - make_interval(secs => ?))
                    """.trimIndent(),
                ).use { st ->
                    st.setTimestamp(1, raceOver)
                    st.setInt(2, IDLE_FLUSH_SECONDS)
                    st.executeQuery().use { rs -> rs.next() && rs.getLong(1) == 0L }
                }
        }

    private fun tableStatuses(vararg ids: Long): List<String> =
        races.connect().use { c ->
            c.createStatement().use { st ->
                st.executeQuery("SELECT table_status FROM r_table WHERE table_id IN (${ids.joinToString()}) ORDER BY table_id").use { rs ->
                    buildList { while (rs.next()) add(rs.getString(1)) }
                }
            }
        }

    private fun longs(
        c: Connection,
        sql: String,
    ): List<Long> = c.createStatement().use { st -> st.executeQuery(sql).use { rs -> buildList { while (rs.next()) add(rs.getLong(1)) } } }

    // ── the day every case starts from ───────────────────────────────────────────────────────

    private lateinit var db: TestDbScope
    private lateinit var database: RaceDatabase
    private lateinit var docs: HoldingDocuments
    private lateinit var races: LedgerRaces
    private lateinit var docRoot: File
    private val c by lazy { CashLedgerCase(db, { docRoot }, "zbon-closing") }
    private val fixture by lazy { ClosingTippedDay(db.seed, DEVICE, "ZCP") }
    private val retries = RetryLog()
    private var tresorId = 0L

    /** Run once, inside the closing's session lock before its first attempt, when set; cleared when it fires. */
    @Volatile private var sessionLockGranted: (() -> Unit)? = null

    /** How many forecasts (pre-checks and binds) the closings of this case derived. */
    private val forecasts = AtomicInteger()

    /** Run once, after the closing's first forecast (its pre-check), when set; cleared when it fires. */
    @Volatile private var precheckHook: (() -> Unit)? = null

    private val overrides =
        module {
            single<IShopConfigurationManager> {
                object : IShopConfigurationManager by ShopConfigurationManager {
                    override suspend fun getDocumentStoragePath(): String = docRoot.absolutePath
                }
            }
            single<KassenbuchDocuments> { docs.also { it.delegate = KassenbuchDocumentsImpl(get(), get(), get(), get()) } }
            single<TableSessionRepository> { HeldSessionLocks(TableSessionRepositoryImpl(get(), ::currentTimeStamp)) }
            // The test database's engine, whose session lock runs [sessionLockGranted] once it is granted.
            single<DatabaseEngine> { HookedSessionLockEngine(db.engine) { sessionLockGranted?.also { sessionLockGranted = null }?.invoke() } }
            // The production forecaster, whose first forecast runs [precheckHook] and whose forecasts are counted.
            single<ClosingEigenbelegForecaster> {
                object : ClosingEigenbelegForecaster(get(), get(), get(), get(), get(), get(), get(), get(), get()) {
                    override fun adjusted(forecast: ClosingEigenbelegForecast): ClosingEigenbelegForecast {
                        forecasts.incrementAndGet()
                        precheckHook?.also { precheckHook = null }?.invoke()
                        return forecast
                    }
                }
            }
        }

    /**
     * A fresh database with the fixture's shop, admin, registered terminal and tenders (TSE disabled), one cash
     * sale of anna with a 3.00 tip, the Ladenkasse funded 100.00, and a non-fiscal Tresor funded 50.00 that is the
     * daily Geldtransit target, so every closing moves its cash takings there inside its locked transaction.
     */
    private fun scenario(block: suspend (HttpClient) -> Unit) {
        docRoot = Files.createTempDirectory("zbon-closing-pg").toFile()
        forecasts.set(0)
        try {
            TestDbScope.open().use { scope ->
                db = scope
                docs = HoldingDocuments(scope.engine)
                database = RaceDatabase(scope.postgres)
                races = LedgerRaces(database, docs)
                c.reset()
                database.boundLockWaits()
                testApp(setupData = { seed() }, overrides = listOf(overrides), engine = { scope.engine }) { client ->
                    try {
                        block(client)
                    } finally {
                        retries.stop()
                        sessionLockGranted = null
                        precheckHook = null
                        docs.clearHold()
                        fixture.stopRoutingToSafe()
                        BillNumberTracker.clearAll()
                    }
                }
            }
        } finally {
            docRoot.deleteRecursively()
        }
    }

    private fun seed() {
        fixture.seed(listOf(SeededTippedDay.Sale("anna", "3.00")))
        fixture.fund(null, "100.00")
        tresorId = fixture.routeTakingsToSafe()
        fixture.fund(tresorId, "50.00")
        kotlinx.coroutines.runBlocking { ShopConfigurationManager.refreshConfiguration() }
    }

    // ── requests ─────────────────────────────────────────────────────────────────────────────

    /** The closing, as `POST /api/z-bon` calls it with no count, payout or top-up. */
    private suspend fun close(): ZBonDto.ZBonResponseDto = zBons().createReport(admin(), DEVICE)

    private fun deposit(amount: String) = c.deposit(amount, text = DEPOSIT_TEXT)

    private fun transfer(
        from: Long,
        to: Long,
        amount: BigDecimal,
    ) = c.transfer(from, to, amount)

    private fun tipPayout(
        amount: String,
        method: TipPayoutMethod,
    ) = c.tipPayout(fixture.waiters.getValue("anna"), amount, method)

    private fun zBons(): ZBonService = koin()

    private fun kassenbuch(): KassenbuchService = koin()

    private fun transfers(): CashBookTransferService = koin()

    private fun closes(): CashBookCloseService = koin()

    private inline fun <reified T : Any> koin(): T = GlobalContext.get().get()

    // ── what a case reads, on the shared case helper ─────────────────────────────────────────

    private fun counts(): CashLedgerCase.Counts = c.counts()

    private fun zBonCount(): Int = c.zBonCount()

    private fun rowsOf(cashBookId: Long): List<CashLedgerCase.Row> = c.rowsOf(cashBookId)

    /** The one deposit a race booked. */
    private fun depositRow(): CashLedgerCase.Row = c.rowWithText(DEPOSIT_TEXT)

    private suspend fun availableCash(cashBookId: Long?): BigDecimal = BigDecimal(kassenbuch().getAvailableCash(cashBookId).availableCash)

    private fun admin(): String = c.admin()

    private fun ladenkasse(): Long = c.ladenkasse()

    private fun assertNoStrandedEntry() = c.assertNoStrandedEntry()

    private fun assertCloseMatchesLockedEntries(counted: BigDecimal) = c.assertCloseMatchesLockedEntries(tresorId, counted)

    private fun assertSeriesAndChain(
        rows: List<CashLedgerCase.Row>,
        expected: Int,
    ) = c.assertSeriesAndChain(rows, expected)

    private fun assertInsufficientCash(refusal: Throwable?) = c.assertInsufficientCash(refusal)

    private fun assertDecimal(
        expected: BigDecimal,
        actual: BigDecimal,
        message: String,
    ) = c.assertDecimal(expected, actual, message)

    /** The closing locked its own fiscal entries into itself, and no fiscal entry is stranded. */
    private fun assertClosingLockedItsEntries(zBonId: Long) {
        val fiscal = rowsOf(ladenkasse())
        assertTrue(fiscal.any { it.locked && it.zBonId == zBonId }, "the closing locked its own entries: $fiscal")
        assertNoStrandedEntry()
    }

    /** Every closing opens at the previous one's closing balance, and that balance is its last locked entry's. */
    private fun assertClosingBalancesChain() {
        data class Closing(
            val id: Long,
            val nummer: Long,
            val opening: BigDecimal,
            val closing: BigDecimal,
        )
        val closings =
            db.sql.rows("SELECT zbon_id, zbon_nummer, opening_balance, closing_balance FROM zbon ORDER BY zbon_nummer").map {
                Closing(
                    (it["zbon_id"] as Number).toLong(),
                    (it["zbon_nummer"] as Number).toLong(),
                    it["opening_balance"] as BigDecimal,
                    it["closing_balance"] as BigDecimal,
                )
            }
        val fiscal = rowsOf(ladenkasse())
        closings.zipWithNext { previous, next -> assertDecimal(previous.closing, next.opening, "Z-Bon ${next.nummer} opens where ${previous.nummer} closed") }
        closings.forEach { z ->
            val last = fiscal.last { it.zBonId == z.id }
            assertDecimal(z.closing, last.balance, "Z-Bon ${z.nummer}'s closing balance is its last entry's balance: $fiscal")
        }
    }

    private fun assertNothingToClose(refusal: Throwable?) {
        assertTrue(
            refusal is PosException && refusal.code == PosErrorCode.ZBON_NOTHING_TO_CLOSE,
            "the refusal is the nothing-to-close gate, not some other error: $refusal",
        )
    }

    /**
     * The retry messages of the retry layer around the closing, captured while [start]ed: `withRetryThrows`
     * ([TransactionRetry], INFO, "hit a retryable conflict"), the only retry left on the engine (Exposed's own
     * transaction attempts, which this log used to capture as well, no longer exist on `Transactor`).
     */
    private class RetryLog {
        private val logger = LoggerFactory.getLogger(TransactionRetry::class.java) as Logger
        private val appender = ListAppender<ILoggingEvent>()
        private var level: Level? = null
        private var started = false

        fun start() {
            appender.list.clear()
            appender.start()
            level = logger.level
            started = true
            logger.level = Level.DEBUG
            logger.addAppender(appender)
        }

        fun stop() {
            if (!started) return
            started = false
            logger.detachAppender(appender)
            logger.level = level
            appender.stop()
        }

        fun messages(): List<String> =
            appender.list
                .toList()
                .map { "${it.loggerName}: ${it.formattedMessage}" }
                .filter { "retryable conflict" in it }
    }

    /**
     * The real session repository whose `lockRow`, once [arm]ed, holds its next call on a latch: [awaitReached] sees
     * the call arrive, [release] lets it (and every later one) through. Every wait is bounded by [HOLD_MS]; an
     * unreleased hold fails the held call instead of hanging it, so the closing's session lock is always freed.
     */
    private class HeldSessionLocks(
        private val delegate: TableSessionRepository,
    ) : TableSessionRepository by delegate {
        @Volatile private var armed = false
        private val reached = CountDownLatch(1)
        private val released = CountDownLatch(1)

        fun arm() {
            armed = true
        }

        fun awaitReached(): Boolean = reached.await(HOLD_MS, TimeUnit.MILLISECONDS)

        fun release() = released.countDown()

        override fun lockRow(id: Long): Boolean {
            if (armed) {
                armed = false
                reached.countDown()
                check(released.await(HOLD_MS, TimeUnit.MILLISECONDS)) { "the held session lock of $id was never released" }
            }
            return delegate.lockRow(id)
        }
    }

    /** The production engine ([delegate]) whose `withSessionLock` runs [granted] first inside the lock, before its block. */
    private class HookedSessionLockEngine(
        private val delegate: DatabaseEngine,
        private val granted: () -> Unit,
    ) : DatabaseEngine by delegate {
        override val writeLock: WriteLock =
            object : WriteLock by delegate.writeLock {
                override suspend fun <T> withSessionLock(
                    key: LockKey,
                    block: suspend () -> T,
                ): T =
                    delegate.writeLock.withSessionLock(key) {
                        granted()
                        block()
                    }
            }
    }

    private companion object {
        /** How long [HeldSessionLocks] holds or waits at most. */
        const val HOLD_MS = 30_000L

        /** How long [settledDeadlocks] polls: past Postgres's ten-second idle stats flush. */
        const val DEADLOCK_FLUSH_MS = 12_000L

        /** Postgres's idle stats flush (`PGSTAT_IDLE_INTERVAL`, ten seconds) plus a second of margin. */
        const val IDLE_FLUSH_SECONDS = 11

        const val DEVICE = "zbon-closing-device"

        /** What a closing of the seeded day writes to the Kassenbuch: its aggregate and the Geldtransit's two legs. */
        const val CLOSING_HEADERS = 3

        const val DEPOSIT_TEXT = "Wechselgeld ZCP"

        /** How long a Kassenbuch writer may take when nothing holds `CASH_LEDGER`: generous for a loaded machine. */
        const val WRITER_AT_ONCE_MS = 5_000L
    }
}
