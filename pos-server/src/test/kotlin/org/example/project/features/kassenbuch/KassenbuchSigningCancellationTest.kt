package org.example.project.features.kassenbuch

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.DelicateCoroutinesApi
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.GlobalScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.datetime.LocalDateTime
import org.example.project.core.config.IShopConfigurationManager
import org.example.project.core.config.ShopConfigurationManager
import org.example.project.core.domain.dto.kassenbuch.KassenbuchDto
import org.example.project.core.domain.dto.tse.TseConfigDto
import org.example.project.core.domain.dto.tse.TseDto
import org.example.project.core.domain.enums.kassenbuch.KassenbuchEntryType
import org.example.project.core.domain.enums.setup.TseMode
import org.example.project.core.domain.enums.tse.TseFailureBehavior
import org.example.project.features.bill.data.service.BillNumberTracker
import org.example.project.features.fiscalgolden.DeviceCacheState
import org.example.project.features.fiscalgolden.GoldenClock
import org.example.project.features.fiscalgolden.RecordingTseDevice
import org.example.project.features.fiscalgolden.recordingTseAdmin
import org.example.project.features.kassenbuch.data.repository.KassenbuchRecordRepositoryImpl
import org.example.project.features.kassenbuch.domain.models.NewKassenbuchEntry
import org.example.project.features.kassenbuch.domain.repository.KassenbuchRecordRepository
import org.example.project.features.kassenbuch.domain.service.KassenbuchService
import org.example.project.features.tse.data.service.PendingSweepSources
import org.example.project.features.tse.data.service.TsePendingSweeper
import org.example.project.features.tse.data.service.TseSigningRetryService
import org.example.project.features.tse.domain.provider.TseAdminProvider
import org.example.project.features.tse.domain.provider.TseSignProvider
import org.example.project.testutils.seed.SeededTippedDay
import org.example.project.testutils.seed.TestDbScope
import org.example.project.testutils.seed.closing.ClosingDocuments
import org.example.project.testutils.seed.closing.ClosingTippedDay
import org.example.project.testutils.seed.closing.TableDump
import org.example.project.testutils.testApp
import org.example.project.utils.formatter.TimeProvider
import org.example.project.utils.formatter.currentTimeStamp
import org.example.project.utils.formatter.registerTimeProvider
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.koin.core.context.GlobalContext
import org.koin.dsl.module
import java.io.File
import java.math.BigDecimal
import java.sql.SQLException
import java.util.UUID
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * A signed Kassenbuch entry (`KassenbuchService.createEntry`) and a cancelled request, and the retry of its locked
 * transaction (fiscal slice 4, lead rulings 4, 5 and 8), through the production graph:
 * - cancelled while the device call runs, the outcome is written once the call returns;
 * - cancelled after the entry committed and before the TSE call, the entry is still signed and its
 *   `CREATE_CASH_BOOK_ENTRY` audit row is SUCCESS (from the commit to the recorded outcome the request runs under
 *   `NonCancellable`);
 * - a serialization failure in the locked transaction retries the transaction, and the TSE is called once;
 * - cancelled during the wait after a serialization failure, before any commit, nothing is written, the TSE is not
 *   called and the audit row is FAILED (only the span from the commit to the recorded outcome is non-cancellable);
 * - cancelled inside the locked transaction, after the insert and before the commit returns, the entry is still
 *   signed once and audited SUCCESS (the attempt's `tx.run` runs under `NonCancellable`).
 *
 * Seams: [FaultingRecords] (the production [KassenbuchRecordRepository] whose next `insertEntry` throws a
 * serialization failure once armed, and which notes each insert), [HoldingDevice] (the recording device whose next
 * `finishTransaction` waits, non-cancellably, for the test) and [CancellingConfig] (the production configuration
 * manager whose first `getTseMode` after an insert cancels the armed job: the signer's read, after the commit and
 * before the TSE call).
 */
@DisplayName("Kassenbuch signed entry: cancelled requests and the retried transaction")
@Tag("testdb")
class KassenbuchSigningCancellationTest {
    private lateinit var db: TestDbScope

    @TempDir
    lateinit var docRoot: File

    private val clock = GoldenClock()
    private val recording = RecordingTseDevice(clock, TseMode.NORMAL.name)
    private val device = HoldingDevice(recording)
    private val records by lazy { FaultingRecords() }
    private val config by lazy { CancellingConfig(records) { docRoot } }
    private val fixture by lazy { ClosingTippedDay(db.seed, DEVICE, "KSC") }
    private var receipts = 0

    private val overrides =
        module {
            single<TseSignProvider> { device }
            single<TseAdminProvider> { recordingTseAdmin(recording, File(docRoot, "tse-export")) }
            single(createdAtStart = true) { TseSigningRetryService(get()) }
            single(createdAtStart = true) { TsePendingSweeper(get(), get(), get(), PendingSweepSources(get(), get(), get(), get())) }
            single<IShopConfigurationManager> { config }
            single<KassenbuchRecordRepository> { records }
        }

    @Test
    fun `cancelled during the device call, the outcome is recorded once the call returns`() =
        scenario {
            val documentId = receipt()
            val hold = HoldingDevice.Hold()
            device.hold = hold
            val auditBefore = auditRows().size
            val job =
                request { kassenbuch().createEntry(admin(), DEVICE, depositRequest("10.00", documentId)) }
                    .also { job ->
                        job.start()
                        hold.entered.await()
                        job.cancel()
                        hold.release.complete(Unit)
                        job.join()
                    }

            assertTrue(job.isCancelled, "the request's job was cancelled")
            val entryId = run { lastHeaderId() }
            run {
                val entry = header(entryId)
                assertEquals("SIGNED", entry["tse_signing_status"])
                assertNotNull(entry["tse_transaction_id"], "the signed TSE transaction is linked")
                assertEquals(0, count("tse_signing_queue"), "no queue row")
            }
            assertEquals(listOf("CREATE_CASH_BOOK_ENTRY|SUCCESS|$entryId"), auditRows().drop(auditBefore))
        }

    @Test
    fun `cancelled after the commit, the entry is still signed`() =
        scenario {
            val documentId = receipt()
            val auditBefore = auditRows().size
            val callsBefore = recording.calls().size
            val job =
                request { kassenbuch().createEntry(admin(), DEVICE, depositRequest("10.00", documentId)) }
                    .also { job ->
                        records.inserted = false
                        config.cancel = job
                        job.start()
                        job.join()
                    }

            check(config.cancel == null) { "the seam never fired" }
            assertTrue(job.isCancelled, "the request's job was cancelled")
            val entryId = run { lastHeaderId() }
            run {
                val entry = header(entryId)
                assertEquals(listOf("SIGNED", "$documentId"), listOf(entry["tse_signing_status"], entry["linked_document_id"]))
                assertNotNull(entry["tse_transaction_id"], "the signed TSE transaction is linked")
                assertEquals(0, count("tse_signing_queue"), "no queue row")
            }
            assertTrue(recording.calls().size > callsBefore, "the TSE was called")
            // Ruling 8: the request's audit row is SUCCESS, not the FAILED row of a cancellation.
            assertEquals(listOf("CREATE_CASH_BOOK_ENTRY|SUCCESS|$entryId"), auditRows().drop(auditBefore))
        }

    @Test
    fun `the phase-1 transaction is retried on a serialization failure and the TSE is called once`() =
        scenario {
            val documentId = receipt()
            val headersBefore = run { count("kassenbuch_header") }
            val callsBefore = recording.calls()
            records.failNextInsert = true

            val created = kassenbuch().createEntry(admin(), DEVICE, depositRequest("10.00", documentId))

            assertEquals(2, records.insertAttempts.get(), "the failed attempt and the retried one")
            assertEquals(headersBefore + 1, run { count("kassenbuch_header") }, "one entry")
            val entryId = created.entries.single().id
            run {
                val entry = header(entryId)
                assertEquals(listOf("SIGNED", "$documentId"), listOf(entry["tse_signing_status"], entry["linked_document_id"]))
            }
            val newCalls = recording.calls().drop(callsBefore.size)
            assertEquals(1, newCalls.count { it.method == "finishTransaction" }, "the TSE signs once: $newCalls")
        }

    @Test
    fun `cancelled during the retry wait after a serialization failure, nothing is written`() =
        scenario {
            val documentId = receipt()
            val headersBefore = run { count("kassenbuch_header") }
            val callsBefore = recording.calls().size
            val auditBefore = auditRows().size
            var cancellation: CancellationException? = null
            val job =
                request {
                    try {
                        kassenbuch().createEntry(admin(), DEVICE, depositRequest("10.00", documentId))
                    } catch (e: CancellationException) {
                        cancellation = e
                        throw e
                    }
                }
            records.failNextInsert = true
            records.cancelOnFail = job
            job.start()
            job.join()

            assertTrue(job.isCancelled, "the request's job was cancelled")
            assertEquals(1, records.insertAttempts.get(), "the failed attempt only; the cancelled wait ends the retry")
            assertEquals(headersBefore, run { count("kassenbuch_header") }, "no entry")
            assertEquals(callsBefore, recording.calls().size, "no device call")
            val e = checkNotNull(cancellation) { "the request did not end with a cancellation" }
            assertEquals(
                listOf("CREATE_CASH_BOOK_ENTRY|FAILED|FAILED|ERROR: ${e::class.simpleName}: ${e.message}"),
                auditRows().drop(auditBefore),
            )
        }

    @Test
    fun `cancelled inside the committed attempt, the entry is still signed once`() =
        scenario {
            val documentId = receipt()
            val auditBefore = auditRows().size
            val callsBefore = recording.calls().size
            val job = request { kassenbuch().createEntry(admin(), DEVICE, depositRequest("10.00", documentId)) }
            records.cancelOnInsert = job
            job.start()
            job.join()

            check(records.cancelOnInsert == null) { "the seam never fired" }
            assertTrue(job.isCancelled, "the request's job was cancelled")
            val entryId = run { lastHeaderId() }
            run {
                val entry = header(entryId)
                assertEquals(listOf("SIGNED", "$documentId"), listOf(entry["tse_signing_status"], entry["linked_document_id"]))
                assertNotNull(entry["tse_transaction_id"], "the signed TSE transaction is linked")
                assertEquals(0, count("tse_signing_queue"), "no queue row")
            }
            val newCalls = recording.calls().drop(callsBefore)
            assertEquals(1, newCalls.count { it.method == "finishTransaction" }, "the TSE signs once: $newCalls")
            assertEquals(listOf("CREATE_CASH_BOOK_ENTRY|SUCCESS|$entryId"), auditRows().drop(auditBefore))
        }

    // ── the day every case starts from ──────────────────────────────────────────────────────────

    /** Shop 1 with a NORMAL/QUEUE TSE, one tipped cash sale and the Ladenkasse funded 100.00; [block] runs at 12:00. */
    private fun scenario(block: suspend () -> Unit) {
        val cache = DeviceCacheState.takeAndReset()
        try {
            // The scope opens before the app: the eagerly created sweeper resolves [records], which needs the engine.
            TestDbScope.open().use { scope ->
                db = scope
                testApp(setupData = { seed() }, overrides = listOf(overrides), engine = { scope.engine }) { _ ->
                    try {
                        clock.at("2026-03-02T12:00")
                        records.insertAttempts.set(0)
                        block()
                    } finally {
                        restore()
                    }
                }
            }
        } finally {
            registerTimeProvider(TimeProvider.SYSTEM_DEFAULT)
            BillNumberTracker.clearAll()
            cache.restore()
        }
    }

    private fun seed() {
        registerTimeProvider(clock)
        clock.at("2026-03-02T08:00")
        db.seed.shop()
        runBlocking {
            ShopConfigurationManager.setTseConfig(
                TseConfigDto.TseConfig(mode = TseMode.NORMAL, timeAdminPin = "86420", failureBehavior = TseFailureBehavior.QUEUE),
            )
        }
        clock.at("2026-03-02T10:00")
        fixture.seed(listOf(SeededTippedDay.Sale("anna", "3.00")))
        // The fixture creates a shop of its own; only shop 1 is read, so the second is removed again.
        db.seed.deleteShopsExcept(1L)
        clock.at("2026-03-02T11:00")
        fixture.fund(null, "100.00")
        runBlocking { ShopConfigurationManager.refreshConfiguration() }
    }

    private suspend fun restore() {
        ShopConfigurationManager.setTseConfig(
            TseConfigDto.TseConfig(mode = TseMode.DISABLED, timeAdminPin = "86420", failureBehavior = TseFailureBehavior.QUEUE),
        )
        ShopConfigurationManager.refreshConfiguration()
    }

    /** [call] in its own lazily started coroutine, not a child of the test's: the case starts, cancels and joins it. */
    @OptIn(DelicateCoroutinesApi::class)
    private fun request(call: suspend () -> Any?): Job = GlobalScope.launch(Dispatchers.Default, start = CoroutineStart.LAZY) { call() }

    private fun depositRequest(
        amount: String,
        documentId: Long,
    ) = KassenbuchDto.CreateKassenbuchEntryRequestDto(
        entryType = KassenbuchEntryType.CASH_DEPOSIT,
        lines = listOf(KassenbuchDto.EntryLineDto(vatRate = "0", amount = amount)),
        belegtext = "Wechselgeld",
        belegDatum = "02.03.2026",
        documentId = documentId,
    )

    /** A receipt row as an upload leaves it. */
    private fun receipt(): Long {
        receipts += 1
        val name = "receipt-$receipts.pdf"
        return run {
            ClosingDocuments(db.seed)
                .create(
                    filename = name,
                    fileType = "RECEIPT",
                    filePath = "2026/03/$name",
                    fileSize = 16L,
                    uploadedAt = currentTimeStamp(),
                    uploadedBy = UUID.fromString(admin()),
                    contentHash = "cancellation-$name",
                ).id
        }
    }

    private fun admin(): String =
        run {
            db.seed
                .employeeByUsername("admin")
                .id
                .toString()
        }

    private fun kassenbuch(): KassenbuchService = GlobalContext.get().get()

    /** `<operation>|SUCCESS|<entity_id>`, or `<operation>|FAILED|<entity_id>|<reason>`, by id. */
    private fun auditRows(): List<String> =
        run {
            TableDump(db.sql)
                .dump("transaction_audit_log", listOf("operation", "reason", "entity_id"), "id")
                .lines()
                .drop(1)
                .filter { it.isNotEmpty() }
                .map { line ->
                    val (operation, reason, entityId) = line.split("|", limit = 3)
                    if (reason == "Success") "$operation|SUCCESS|$entityId" else "$operation|FAILED|$entityId|$reason"
                }
        }

    private fun count(from: String): Int =
        db.sql.query("SELECT COUNT(*) FROM $from", emptyArray()) { rs ->
            rs.next()
            rs.getInt(1)
        }

    private fun header(id: Long): Map<String, String?> =
        db.sql.query("SELECT tse_signing_status, tse_transaction_id, linked_document_id FROM kassenbuch_header WHERE id = $id", emptyArray()) { rs ->
            check(rs.next()) { "no kassenbuch_header $id" }
            (1..rs.metaData.columnCount).associate { rs.metaData.getColumnLabel(it).lowercase() to rs.getString(it) }
        }

    private fun lastHeaderId(): Long =
        db.sql.query("SELECT MAX(id) FROM kassenbuch_header", emptyArray()) { rs ->
            rs.next()
            rs.getLong(1)
        }

    // ── the seams ───────────────────────────────────────────────────────────────────────────────

    /**
     * [delegate] whose next `insertEntry` after [failNextInsert] throws a serialization failure, first cancelling
     * [cancelOnFail] when set (the job is then cancelled while the retry waits); notes each insert. With
     * [cancelOnInsert] set, a successful insert cancels that job inside the locked transaction, before it commits.
     */
    private inner class FaultingRecords(
        private val delegate: KassenbuchRecordRepository = KassenbuchRecordRepositoryImpl(db.engine),
    ) : KassenbuchRecordRepository by delegate {
        val insertAttempts = AtomicInteger()

        @Volatile var failNextInsert = false

        @Volatile var cancelOnFail: Job? = null

        @Volatile var cancelOnInsert: Job? = null

        @Volatile var inserted = false

        override fun insertEntry(
            entry: NewKassenbuchEntry,
            cashBookId: Long,
            openingBalance: BigDecimal,
            createdAt: LocalDateTime,
        ): Long {
            insertAttempts.incrementAndGet()
            if (failNextInsert) {
                failNextInsert = false
                cancelOnFail?.cancel()
                cancelOnFail = null
                throw SQLException("could not serialize access due to concurrent update (test fault)", "40001")
            }
            return delegate.insertEntry(entry, cashBookId, openingBalance, createdAt).also {
                inserted = true
                cancelOnInsert?.cancel()
                cancelOnInsert = null
            }
        }
    }

    /**
     * The production configuration manager with the document root at [root]. While [cancel] holds a job, the first
     * `getTseMode` after [records] saw an insert cancels that job and then checks the calling context: inside a
     * `NonCancellable` span that check passes; outside one it throws. In `createSignedEntry` that read is
     * `KassenbuchTseSigner.sign`'s, after the commit and before the TSE call.
     */
    private class CancellingConfig(
        private val records: FaultingRecords,
        private val root: () -> File,
    ) : IShopConfigurationManager by ShopConfigurationManager {
        @Volatile var cancel: Job? = null

        override suspend fun getDocumentStoragePath(): String = root().absolutePath

        override suspend fun getTseMode(): TseMode {
            val mode = ShopConfigurationManager.getTseMode()
            val job = cancel
            if (job != null && records.inserted) {
                cancel = null
                job.cancel()
                currentCoroutineContext().ensureActive()
            }
            return mode
        }
    }

    /** [delegate] whose next `finishTransaction` after [hold] is set waits for the test, then signs. */
    private class HoldingDevice(
        private val delegate: RecordingTseDevice,
    ) : TseSignProvider by delegate {
        class Hold {
            val entered = CompletableDeferred<Unit>()
            val release = CompletableDeferred<Unit>()
        }

        @Volatile var hold: Hold? = null

        override suspend fun finishTransaction(
            transactionNumber: Long,
            processData: String,
            clientId: String,
            processType: String,
        ): TseDto.SignResultDto {
            val held = hold ?: return delegate.finishTransaction(transactionNumber, processData, clientId, processType)
            hold = null
            held.entered.complete(Unit)
            // A device call in flight is not interrupted by the caller's cancellation.
            return withContext(NonCancellable) {
                held.release.await()
                delegate.finishTransaction(transactionNumber, processData, clientId, processType)
            }
        }
    }

    private companion object {
        const val DEVICE = "cancellation-device"
    }
}
