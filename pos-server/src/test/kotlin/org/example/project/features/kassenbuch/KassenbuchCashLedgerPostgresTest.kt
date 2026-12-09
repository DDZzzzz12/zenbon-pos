package org.example.project.features.kassenbuch

import io.ktor.client.HttpClient
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.withTimeout
import org.example.project.core.config.IShopConfigurationManager
import org.example.project.core.config.ShopConfigurationManager
import org.example.project.core.domain.dto.kassenbuch.KassenbuchDto
import org.example.project.core.domain.dto.report.ZBonDto
import org.example.project.core.domain.enums.zBon.TipPayoutMethod
import org.example.project.features.bill.data.service.BillNumberTracker
import org.example.project.features.document.data.service.KassenbuchDocumentsImpl
import org.example.project.features.kassenbuch.domain.service.CashBookCloseService
import org.example.project.features.kassenbuch.domain.service.CashBookTransferService
import org.example.project.features.kassenbuch.domain.service.KassenbuchDocuments
import org.example.project.features.kassenbuch.domain.service.KassenbuchService
import org.example.project.testutils.seed.SeededTippedDay
import org.example.project.testutils.seed.TestDbScope
import org.example.project.testutils.seed.closing.ClosingTippedDay
import org.example.project.testutils.seed.races.CashLedgerCase
import org.example.project.testutils.seed.races.HoldingDocuments
import org.example.project.testutils.seed.races.LedgerRaces
import org.example.project.testutils.seed.races.RaceDatabase
import org.example.project.testutils.testApp
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.EnumSource
import org.koin.core.context.GlobalContext
import org.koin.dsl.module
import java.io.File
import java.math.BigDecimal
import java.math.RoundingMode
import java.nio.file.Files
import java.util.concurrent.TimeUnit
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * Every Kassenbuch and cash-book writer serialises on `FiscalLocks.CASH_LEDGER` (advisory id 5000), proven on a
 * real PostgreSQL: the lock is a no-op on SQLite, so only here can its absence be observed. The writers
 * run through the production service graph (`testApp` on a fresh `TestDb` database per case, step 5 S4o), so a writer that
 * moves to `Transactor` and `engine.writeLock` is exercised unchanged.
 *
 * Every wait is observed, not timed: [LedgerRaces.awaitWaiters] polls `pg_locks` until the expected number of
 * transactions wait, ungranted, on advisory key `FiscalLocks.CASH_LEDGER.id`. A writer that does not take the
 * lock, or finishes before it, fails that poll with a sentence naming it.
 *
 * Three kinds of case:
 * - **Queued races** ([LedgerRaces.queuedTogether]). Two writers queue, one after the other, behind a side transaction
 *   holding the lock, then the lock is released. Each writer has done whatever it does before its lock when it
 *   starts waiting, so a lock taken *after* the reads (misplaced, not missing) lets both read the same balance
 *   or Beleg number: two entries, two withdrawals, two transfers out of the Ladenkasse, a transfer and a close
 *   of the book it fills.
 * - **Held races** ([LedgerRaces.heldFirst]). The first writer is held in its Eigenbeleg ([HoldingDocuments]), past its
 *   balance read, holding the lock and not yet committed; the second writer must then wait on the lock.
 * - **Waits.** While a side transaction holds the lock, each writer waits on it, and completes, writing its rows,
 *   once the side transaction ends.
 *
 * The assertions on outcomes (numbers, balances, refusals) never name which writer went first.
 */
@Tag("testdb")
@Timeout(value = 120, unit = TimeUnit.SECONDS, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
@DisplayName("Every Kassenbuch writer serialises on FiscalLocks.CASH_LEDGER (Postgres)")
class KassenbuchCashLedgerPostgresTest {
    // ── races ──────────────────────────────────────────────────────────────────────────────────

    @Test
    fun `two entries in one book get consecutive distinct Beleg numbers and chained balances`() =
        scenario { _ ->
            val before = rowsOf(ladenkasse())
            val outcomes =
                races.queuedTogether(
                    { kassenbuch().createEntry(admin(), DEVICE, deposit("5.00")) },
                    { kassenbuch().createEntry(admin(), DEVICE, deposit("7.00")) },
                )
            outcomes.forEach { assertTrue(it.isSuccess, "both deposits are booked: $outcomes") }

            val rows = rowsOf(ladenkasse())
            val added = rows.drop(before.size)
            assertEquals(2, added.size, "exactly two new entries: $added")
            val (first, second) = added
            assertEquals(first.belegNr.substringBeforeLast('-'), second.belegNr.substringBeforeLast('-'), "one series")
            assertEquals(first.belegNr.substringAfterLast('-').toInt() + 1, second.belegNr.substringAfterLast('-').toInt(), "consecutive: $added")
            assertEquals(1, rows.count { it.belegNr == second.belegNr }, "distinct: ${rows.map { it.belegNr }}")
            assertDecimal(before.last().balance + first.total, first.balance, "the first chains off the book's last balance")
            assertDecimal(first.balance + second.total, second.balance, "the second chains off the first")
            assertDecimal(before.last().balance + BigDecimal("12.00"), second.balance, "both deposits counted once")
        }

    @Test
    fun `two cash counts queued together - each Eigenbeleg prints its own entry's Beleg number`() =
        scenario { _ ->
            // Both forecast the same number and render it before they queue; the second finds it taken under the lock
            // and renders again with its own (follow-up 12), never meeting the unique index on (cash_book_id, beleg_nr).
            val counted = (BigDecimal(kassenbuch().getCashCountExpectation().expectedCash) - BigDecimal.ONE).toPlainString()
            val before = rowsOf(ladenkasse())
            val outcomes =
                races.queuedTogether(
                    { kassenbuch().recordCashCount(admin(), DEVICE, KassenbuchDto.CashCountRequestDto(counted)) },
                    { kassenbuch().recordCashCount(admin(), DEVICE, KassenbuchDto.CashCountRequestDto(counted)) },
                )
            outcomes.forEach { assertTrue(it.isSuccess, "both counts are booked: $outcomes") }

            val added = rowsOf(ladenkasse()).drop(before.size)
            assertEquals(2, added.size, "exactly two new entries: $added")
            assertEquals(2, added.map { it.belegNr }.distinct().size, "distinct numbers: $added")
            val printed =
                db.sql
                    .rows("SELECT beleg_nr, linked_document_id FROM kassenbuch_header WHERE id IN (${added.joinToString { "${it.id}" }}) ORDER BY id")
                    .map { (it.getValue("beleg_nr") as String) to docs.recordedBelegNrs[(it.getValue("linked_document_id") as Number).toLong()] }
            printed.forEach { (belegNr, onEigenbeleg) -> assertEquals(belegNr, onEigenbeleg, "the Eigenbeleg prints its entry's number: $printed") }
        }

    @Test
    fun `two withdrawals that each fit but not together - exactly one is refused KASSENBUCH_INSUFFICIENT_CASH`() =
        scenario { _ ->
            // The Tresor holds 50.00 and no takings: two 30.00 expenses fit alone, not together.
            val outcomes =
                races.queuedTogether(
                    { kassenbuch().createEntry(admin(), DEVICE, expense("30.00", tresorId, "Race A")) },
                    { kassenbuch().createEntry(admin(), DEVICE, expense("30.00", tresorId, "Race B")) },
                )
            assertEquals(1, outcomes.count { it.isSuccess }, "exactly one withdrawal fits: $outcomes")
            assertInsufficientCash(outcomes.single { it.isFailure }.exceptionOrNull())
            assertDecimal(BigDecimal("20.00"), rowsOf(tresorId).last().balance, "50.00 − 30.00, never −10.00")
        }

    @Test
    fun `two transfers out of the Ladenkasse that do not fit together - exactly one is refused, numbers and balances chain in both books`() =
        scenario { _ ->
            val available = availableCash(null)
            val amount = available.divide(BigDecimal(2), 2, RoundingMode.DOWN).add(BigDecimal.ONE)
            val outcomes =
                races.queuedTogether(
                    { transfers().createTransfer(admin(), DEVICE, transfer(ladenkasse(), tresorId, amount)) },
                    { transfers().createTransfer(admin(), DEVICE, transfer(ladenkasse(), tresorId, amount)) },
                )
            assertEquals(1, outcomes.count { it.isSuccess }, "exactly one transfer fits: $outcomes")
            assertInsufficientCash(outcomes.single { it.isFailure }.exceptionOrNull())
            assertDecimal(available - amount, availableCash(null), "one transfer taken, the drawer never below zero")
            assertSeriesAndChain(rowsOf(ladenkasse()), 2)
            assertSeriesAndChain(rowsOf(tresorId), 2)
        }

    @Test
    fun `two transfers that both fit get consecutive distinct Beleg numbers and chained balances in both books`() =
        scenario { _ ->
            val outcomes =
                races.queuedTogether(
                    { transfers().createTransfer(admin(), DEVICE, transfer(ladenkasse(), tresorId, BigDecimal("10.00"))) },
                    { transfers().createTransfer(admin(), DEVICE, transfer(ladenkasse(), tresorId, BigDecimal("15.00"))) },
                )
            outcomes.forEach { assertTrue(it.isSuccess, "both transfers are booked: $outcomes") }
            assertSeriesAndChain(rowsOf(ladenkasse()), 3)
            assertSeriesAndChain(rowsOf(tresorId), 3)
            assertDecimal(BigDecimal("75.00"), rowsOf(tresorId).last().balance, "50.00 + 10.00 + 15.00")
        }

    /**
     * The transfer queues first, so Postgres grants it first (waiters are granted in queue order) and the close
     * books after it. A close whose lock came after its balance read would then have read the Tresor without
     * the transfer and locked the transfer's leg anyway.
     */
    @Test
    fun `a transfer into the Tresor queued with a close of the Tresor - the close's book_balance equals the balance of the entries it locked`() =
        scenario { _ ->
            val counted = BigDecimal(closes().preview(tresorId).bookBalance) - BigDecimal.ONE
            val outcomes =
                races.queuedTogether(
                    { transfers().createTransfer(admin(), DEVICE, transfer(ladenkasse(), tresorId, BigDecimal("10.00"))) },
                    { closes().close(admin(), tresorId, counted) },
                )
            outcomes.forEach { assertTrue(it.isSuccess, "the transfer and the close both succeed: $outcomes") }
            assertCloseMatchesLockedEntries(counted)
        }

    @Test
    fun `a transfer out of the Ladenkasse and a withdrawal from it never overdraw it together`() =
        scenario { _ ->
            val available = availableCash(null)
            // Each fits on its own; together they exceed what the drawer can pay out.
            val amount = available.divide(BigDecimal(2), 2, RoundingMode.DOWN).add(BigDecimal.ONE)
            val outcomes =
                races.heldFirst(
                    HoldingDocuments.Site.RECORD_EIGENBELEG,
                    first = { transfers().createTransfer(admin(), DEVICE, transfer(ladenkasse(), tresorId, amount)) },
                    second = { kassenbuch().createEntry(admin(), DEVICE, withdrawal(amount)) },
                )
            assertEquals(1, outcomes.count { it.isSuccess }, "exactly one of the two outflows fits: $outcomes")
            assertInsufficientCash(outcomes.single { it.isFailure }.exceptionOrNull())
            assertDecimal(available - amount, availableCash(null), "one outflow taken, the drawer never below zero")
        }

    @Test
    fun `a cash-book close held in its Eigenbeleg and a transfer into that book - the close's book_balance equals the balance of the entries it locked`() =
        scenario { _ ->
            val counted = BigDecimal(closes().preview(tresorId).bookBalance) - BigDecimal.ONE
            val outcomes =
                races.heldFirst(
                    HoldingDocuments.Site.RECORD_EIGENBELEG,
                    first = { closes().close(admin(), tresorId, counted) },
                    second = { transfers().createTransfer(admin(), DEVICE, transfer(ladenkasse(), tresorId, BigDecimal("10.00"))) },
                )
            outcomes.forEach { assertTrue(it.isSuccess, "the close and the transfer both succeed: $outcomes") }
            // The close's locked transaction, held in its difference Eigenbeleg's record, ran READ COMMITTED.
            assertEquals(listOf("read committed"), docs.isolations.toList(), "the isolation of the close's locked transaction")
            assertCloseMatchesLockedEntries(counted)
        }

    @Test
    fun `a transfer into a book held in its Eigenbeleg and a close of that book - the close's book_balance equals the balance of the entries it locked`() =
        scenario { _ ->
            val counted = BigDecimal(closes().preview(tresorId).bookBalance) - BigDecimal.ONE
            val outcomes =
                races.heldFirst(
                    HoldingDocuments.Site.RECORD_EIGENBELEG,
                    first = { transfers().createTransfer(admin(), DEVICE, transfer(ladenkasse(), tresorId, BigDecimal("10.00"))) },
                    second = { closes().close(admin(), tresorId, counted) },
                )
            outcomes.forEach { assertTrue(it.isSuccess, "the transfer and the close both succeed: $outcomes") }
            // The transfer's locked transaction, held in its first record, ran READ COMMITTED (as dbQuery did).
            assertEquals(listOf("read committed"), docs.isolations.toList(), "the isolation of the transfer's locked transaction")
            assertCloseMatchesLockedEntries(counted)
        }

    // ── waits ──────────────────────────────────────────────────────────────────────────────────

    /** A writer, how the case prepares its call, and the rows a completed call adds. */
    enum class Writer(
        val headers: Int,
        val payouts: Int = 0,
        val closes: Int = 0,
    ) {
        CREATE_TRANSFER(headers = 2),
        REVERSE_TRANSFER(headers = 2),
        CLOSE(headers = 1, closes = 1),
        SETTLE_TIP_BANK_PAYROLL(headers = 0, payouts = 1),
        REVERSE_TIP_SETTLEMENT(headers = 0, payouts = 1),
        PAY_OUT_TIP_IN_CASH(headers = 1, payouts = 1),
        REVERSE_TIP_PAYOUT(headers = 1, payouts = 1),
        RECORD_CASH_COUNT(headers = 1),
        CREATE_CORRECTION(headers = 2),
    }

    @ParameterizedTest(name = "{0} waits while CASH_LEDGER is held elsewhere")
    @EnumSource(Writer::class)
    fun `while CASH_LEDGER is held elsewhere, every writer waits`(writer: Writer) =
        scenario { client ->
            val call = prepare(writer, client)
            val before = counts()
            races.withSideLock { release ->
                val job = async(Dispatchers.IO) { runCatching { call() } }
                races.awaitWaiters(1, "$writer", job)
                release()
                val outcome = withTimeout(LedgerRaces.COMPLETES_WITHIN_MS) { job.await() }
                assertTrue(outcome.isSuccess, "$writer failed after the lock was released: ${outcome.exceptionOrNull()}")
            }
            assertEquals(CashLedgerCase.Counts(writer.headers, writer.payouts, writer.closes), counts() - before, "$writer wrote its rows once")
        }

    /** Books what [writer] needs before the lock is taken, and returns the writer's call. */
    private suspend fun prepare(
        writer: Writer,
        client: HttpClient,
    ): suspend () -> Any {
        when (writer) {
            Writer.CREATE_TRANSFER -> {
                return { transfers().createTransfer(admin(), DEVICE, transfer(ladenkasse(), tresorId, BigDecimal("10.00"))) }
            }
            Writer.REVERSE_TRANSFER -> {
                val original = transfers().createTransfer(admin(), DEVICE, transfer(ladenkasse(), tresorId, BigDecimal("10.00")))
                return { transfers().reverseTransfer(admin(), DEVICE, original.transferId, "Falsch gebucht") }
            }
            Writer.CLOSE -> {
                val counted = BigDecimal(closes().preview(tresorId).bookBalance) - BigDecimal.ONE
                return { closes().close(admin(), tresorId, counted) }
            }
            Writer.SETTLE_TIP_BANK_PAYROLL -> {
                val zBon = fixture.close(client)
                return { kassenbuch().payOutEmployeeTip(admin(), DEVICE, zBon.id, tipPayout("1.00", TipPayoutMethod.BANK_PAYROLL)) }
            }
            Writer.REVERSE_TIP_SETTLEMENT -> {
                val zBon = fixture.close(client)
                val settlement = kassenbuch().payOutEmployeeTip(admin(), DEVICE, zBon.id, tipPayout("1.00", TipPayoutMethod.BANK_PAYROLL))
                return {
                    kassenbuch().reverseEmployeeTipSettlement(
                        admin(),
                        DEVICE,
                        zBon.id,
                        settlement.payoutId!!,
                        ZBonDto.ReverseTipPayoutRequestDto(reason = "doch bar gezahlt"),
                    )
                }
            }
            Writer.PAY_OUT_TIP_IN_CASH -> {
                val zBon = fixture.close(client)
                return { kassenbuch().payOutEmployeeTip(admin(), DEVICE, zBon.id, tipPayout("1.00", TipPayoutMethod.CASH)) }
            }
            Writer.REVERSE_TIP_PAYOUT -> {
                val zBon = fixture.close(client)
                val payout = kassenbuch().payOutEmployeeTip(admin(), DEVICE, zBon.id, tipPayout("1.00", TipPayoutMethod.CASH))
                return {
                    kassenbuch().reverseEmployeeTipPayout(
                        admin(),
                        DEVICE,
                        zBon.id,
                        payout.kassenbuchHeaderId!!,
                        ZBonDto.ReverseTipPayoutRequestDto(reason = "falscher Betrag"),
                    )
                }
            }
            Writer.RECORD_CASH_COUNT -> {
                val expected = BigDecimal(kassenbuch().getCashCountExpectation().expectedCash)
                return { kassenbuch().recordCashCount(admin(), DEVICE, KassenbuchDto.CashCountRequestDto((expected - BigDecimal.ONE).toPlainString())) }
            }
            Writer.CREATE_CORRECTION -> {
                val original =
                    kassenbuch()
                        .createEntry(admin(), DEVICE, deposit("10.00"))
                        .entries
                        .single()
                        .id
                return {
                    kassenbuch().createCorrection(
                        admin(),
                        DEVICE,
                        original,
                        KassenbuchDto.CorrectEntryRequestDto(reason = "Betrag falsch", correctedEntry = deposit("12.00", documentId = null)),
                    )
                }
            }
        }
    }

    // ── the day every case starts from ───────────────────────────────────────────────────────

    private lateinit var db: TestDbScope
    private lateinit var docs: HoldingDocuments
    private lateinit var races: LedgerRaces
    private lateinit var docRoot: File
    private val c by lazy { CashLedgerCase(db, { docRoot }, "cash-ledger") }
    private val fixture by lazy { ClosingTippedDay(db.seed, DEVICE, "KCL") }
    private var tresorId = 0L

    private val overrides =
        module {
            single<IShopConfigurationManager> {
                object : IShopConfigurationManager by ShopConfigurationManager {
                    override suspend fun getDocumentStoragePath(): String = docRoot.absolutePath
                }
            }
            single<KassenbuchDocuments> { docs.also { it.delegate = KassenbuchDocumentsImpl(get(), get(), get(), get()) } }
        }

    /**
     * A fresh database with the fixture's shop, admin, registered terminal and tenders (TSE disabled), one
     * cash sale of anna with a 3.00 tip, the Ladenkasse funded 100.00 and a non-fiscal Tresor funded 50.00.
     */
    private fun scenario(block: suspend (HttpClient) -> Unit) {
        docRoot = Files.createTempDirectory("cash-ledger-pg").toFile()
        try {
            TestDbScope.open().use { scope ->
                db = scope
                docs = HoldingDocuments(scope.engine)
                val database = RaceDatabase(scope.postgres)
                races = LedgerRaces(database, docs)
                database.boundLockWaits()
                testApp(setupData = { seed() }, overrides = listOf(overrides), engine = { scope.engine }) { client ->
                    try {
                        block(client)
                    } finally {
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
        tresorId = fixture.createBook("Tresor")
        fixture.fund(tresorId, "50.00")
        kotlinx.coroutines.runBlocking { ShopConfigurationManager.refreshConfiguration() }
    }

    // ── requests and reads, on the shared case helper ──────────────────────────────────────────

    private fun deposit(
        amount: String,
        documentId: Long? = c.receipt(),
    ) = c.deposit(amount, documentId)

    private fun expense(
        amount: String,
        cashBookId: Long,
        belegtext: String,
    ) = c.expense(amount, cashBookId, belegtext)

    private fun withdrawal(amount: BigDecimal) = c.withdrawal(amount)

    private fun transfer(
        from: Long,
        to: Long,
        amount: BigDecimal,
    ) = c.transfer(from, to, amount)

    private fun tipPayout(
        amount: String,
        method: TipPayoutMethod,
    ) = c.tipPayout(fixture.waiters.getValue("anna"), amount, method)

    private fun counts() = c.counts()

    private fun rowsOf(cashBookId: Long) = c.rowsOf(cashBookId)

    private fun admin(): String = c.admin()

    private fun ladenkasse(): Long = c.ladenkasse()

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

    private suspend fun availableCash(cashBookId: Long?): BigDecimal = BigDecimal(kassenbuch().getAvailableCash(cashBookId).availableCash)

    private fun kassenbuch(): KassenbuchService = koin()

    private fun transfers(): CashBookTransferService = koin()

    private fun closes(): CashBookCloseService = koin()

    private inline fun <reified T : Any> koin(): T = GlobalContext.get().get()

    private companion object {
        const val DEVICE = "cash-ledger-device"
    }
}
