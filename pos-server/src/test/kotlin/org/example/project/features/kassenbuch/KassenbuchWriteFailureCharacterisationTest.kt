package org.example.project.features.kassenbuch

import io.ktor.client.HttpClient
import io.ktor.http.HttpStatusCode
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import org.example.project.core.config.IShopConfigurationManager
import org.example.project.core.config.ShopConfigurationManager
import org.example.project.core.domain.dto.document.DocumentSummaryDto
import org.example.project.core.domain.dto.kassenbuch.CashBookDto
import org.example.project.core.domain.dto.kassenbuch.KassenbuchDto
import org.example.project.core.domain.dto.report.ZBonDto
import org.example.project.core.domain.dto.setup.ShopConfigurationDto
import org.example.project.core.domain.dto.tse.TseConfigDto
import org.example.project.core.domain.dto.tse.TseDto
import org.example.project.core.domain.enums.kassenbuch.KassenbuchEntryType
import org.example.project.core.domain.enums.setup.TseMode
import org.example.project.core.domain.enums.tse.TseFailureBehavior
import org.example.project.core.error.PosErrorCode
import org.example.project.features.bill.data.service.BillNumberTracker
import org.example.project.features.document.data.service.KassenbuchDocumentsImpl
import org.example.project.features.fiscalgolden.DeviceCacheState
import org.example.project.features.fiscalgolden.GoldenClock
import org.example.project.features.fiscalgolden.RecordingTseDevice
import org.example.project.features.fiscalgolden.recordingTseAdmin
import org.example.project.features.kassenbuch.domain.models.EigenbelegContent
import org.example.project.features.kassenbuch.domain.models.RenderedDocument
import org.example.project.features.kassenbuch.domain.models.RenderedEigenbeleg
import org.example.project.features.kassenbuch.domain.service.CashBookCloseService
import org.example.project.features.kassenbuch.domain.service.CashBookTransferService
import org.example.project.features.kassenbuch.domain.service.KassenbuchDocuments
import org.example.project.features.kassenbuch.domain.service.KassenbuchService
import org.example.project.features.tse.data.service.PendingSweepSources
import org.example.project.features.tse.data.service.TsePendingSweeper
import org.example.project.features.tse.data.service.TseSigningRetryService
import org.example.project.features.tse.domain.provider.TseAdminProvider
import org.example.project.features.tse.domain.provider.TseSignProvider
import org.example.project.infrastructure.errors.PosException
import org.example.project.testutils.seed.SeededTippedDay
import org.example.project.testutils.seed.TestDbScope
import org.example.project.testutils.seed.closing.ClosingDocuments
import org.example.project.testutils.seed.closing.ClosingTippedDay
import org.example.project.testutils.seed.closing.TableDump
import org.example.project.testutils.seed.testDbApp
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
import java.util.UUID
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.test.fail

/**
 * What a Kassenbuch or cash-book write leaves behind when it fails halfway, on the start code of the
 * writes' move to records (H2, assertions on rows). Every case compares what changed in the database
 * and on disk between before and after the failed call: Kassenbuch headers and lines, `documents` rows
 * (and how many Eigenbelege no entry links), `employee_tip_payout` rows, locked headers,
 * `cash_book_close` rows, the new audit rows (operation, outcome, entity id), the device's signing calls
 * and the files under the document root.
 *
 * Faults come from three seams, all installed through Koin overrides of the production graph:
 * - [FaultingDocuments], the production `KassenbuchDocuments` behind a delegate whose n-th
 *   Eigenbeleg (`renderEigenbeleg`) after
 *   [FaultingDocuments.failOn] throws a [PosException] before rendering;
 * - [HoldingDevice], the scenario's [RecordingTseDevice] whose next `finishTransaction` waits,
 *   non-cancellably like a device call in flight, until the test releases it;
 * - [CancellingConfig], the production configuration manager whose first `getTseMode` after the
 *   request's transaction checked a document (the signer's read, between the commit and the TSE call)
 *   cancels the request's job, once armed.
 *
 * Pin what IS: several cases record a gap of today's code (a half correction, a
 * PENDING entry after a cancellation) that a later task is meant to close or keep.
 */
@DisplayName("Kassenbuch writes failing halfway: what base leaves")
@Tag("testdb")
class KassenbuchWriteFailureCharacterisationTest {
    private lateinit var db: TestDbScope

    @TempDir
    lateinit var docRoot: File

    private val clock = GoldenClock()
    private val recording = RecordingTseDevice(clock, TseMode.NORMAL.name)
    private val device = HoldingDevice(recording)
    private val docs = FaultingDocuments()
    private val config = CancellingConfig(docs) { docRoot }
    private val fixture by lazy { ClosingTippedDay(db.seed, DEVICE, "KWF") }
    private var tresorId = 0L
    private var receipts = 0

    private val overrides =
        module {
            single<TseSignProvider> { device }
            single<TseAdminProvider> { recordingTseAdmin(recording, File(docRoot, "tse-export")) }
            single(createdAtStart = true) { TseSigningRetryService(get()) }
            single(createdAtStart = true) { TsePendingSweeper(get(), get(), get(), PendingSweepSources(get(), get(), get(), get())) }
            single<IShopConfigurationManager> { config }
            single<KassenbuchDocuments> { docs.also { it.delegate = KassenbuchDocumentsImpl(get(), get(), get(), get()) } }
        }

    // ── F1–F3: the Eigenbelege rendered inside the locked transaction ────────────────────────────

    @Test
    fun `F1 a transfer whose second Eigenbeleg render fails books nothing and leaves the first PDF file on disk`() =
        scenario {
            val before = observe()
            docs.failOn(2)
            val refusal = refusalOf { transfers().createTransfer(admin(), DEVICE, transfer(ladenkasse(), tresorId, "10.00")) }
            assertEquals(RENDER_FAULT, refusal)
            assertEquals(
                delta(eigenbelegCalls = 2, files = 1, audit = listOf("CREATE_CASH_TRANSFER|FAILED|FAILED|$RENDER_FAULT_REASON")),
                observe() - before,
            )
        }

    @Test
    fun `F2 a transfer reversal whose second Storno-Eigenbeleg fails books nothing`() =
        scenario {
            val original = transfers().createTransfer(admin(), DEVICE, transfer(ladenkasse(), tresorId, "10.00"))
            val before = observe()
            docs.failOn(2)
            val refusal = refusalOf { transfers().reverseTransfer(admin(), DEVICE, original.transferId, "Falsch gebucht") }
            assertEquals(RENDER_FAULT, refusal)
            assertEquals(
                delta(eigenbelegCalls = 2, files = 1, audit = listOf("REVERSE_CASH_TRANSFER|FAILED|${original.transferId}|$RENDER_FAULT_REASON")),
                observe() - before,
            )
        }

    @Test
    fun `F3 a cash-book close whose Eigenbeleg fails writes no close, no difference, no lock`() =
        scenario {
            val closes = koin<CashBookCloseService>()
            val counted = BigDecimal(closes.preview(tresorId).bookBalance).subtract(BigDecimal.ONE)
            val before = observe()
            docs.failOn(1)
            val refusal = refusalOf { closes.close(admin(), tresorId, counted) }
            assertEquals(RENDER_FAULT, refusal)
            // The close is not audited today, so no audit row either way.
            assertEquals(delta(eigenbelegCalls = 1), observe() - before)
        }

    // ── F4–F6: the Eigenbelege rendered before the entry and recorded in its transaction (follow-up 12) ──

    @Test
    fun `F4 a cash count whose entry is refused after the render leaves its PDF file and no Eigenbeleg row`() =
        scenario {
            val counted = expectedCash().subtract(BigDecimal.ONE).toPlainString()
            val before = observe()
            val refusal = refusalOf { kassenbuch().recordCashCount(admin(), UNKNOWN_DEVICE, KassenbuchDto.CashCountRequestDto(counted)) }
            assertEquals(notATill(), refusal)
            // The cash count is not audited today.
            assertEquals(delta(eigenbelegCalls = 1, files = 1), observe() - before)
        }

    @Test
    fun `F4 a cash count whose render fails books nothing`() =
        scenario {
            val counted = expectedCash().subtract(BigDecimal.ONE).toPlainString()
            val before = observe()
            docs.failOn(1)
            val refusal = refusalOf { kassenbuch().recordCashCount(admin(), DEVICE, KassenbuchDto.CashCountRequestDto(counted)) }
            assertEquals(RENDER_FAULT, refusal)
            assertEquals(delta(eigenbelegCalls = 1), observe() - before)
        }

    @Test
    fun `F5 a correction whose re-entry is refused leaves the Storno booked and answers 409`() =
        scenario {
            val original = deposit("10.00")
            val elsewhere = receipt()
            deposit("5.00", documentId = elsewhere)
            val before = observe()
            val refusal =
                refusalOf {
                    kassenbuch().createCorrection(
                        admin(),
                        DEVICE,
                        original,
                        KassenbuchDto.CorrectEntryRequestDto(
                            reason = "Betrag falsch",
                            correctedEntry = depositRequest("12.00", documentId = null),
                            replacementDocumentId = elsewhere,
                        ),
                    )
                }
            // Follow-up 16: a 409 that says the Storno stays booked, not the link's bare IllegalArgumentException.
            val stornoBelegNr = run { header(original + 2)["beleg_nr"] }
            val originalBelegNr = run { header(original)["beleg_nr"] }
            assertEquals(
                "VALIDATION_FAILED (409): The Storno $stornoBelegNr of Beleg-Nr. $originalBelegNr is booked and signed, but the " +
                    "corrected entry was refused: document $elsewhere is already linked to kassenbuch entry ${original + 1}. " +
                    "Book the corrected entry as a new entry with a document of its own.",
                refusal,
            )
            assertEquals(
                delta(
                    headers = 1,
                    lines = 1,
                    documents = 1,
                    eigenbelegCalls = 1,
                    files = 1,
                    deviceCalls = 2,
                    audit = listOf("CORRECT_CASH_BOOK_ENTRY|FAILED|FAILED|ERROR: PosException: ${refusal.substringAfter("): ")}"),
                ),
                observe() - before,
            )
            run {
                val storno = header(original + 2)
                val stamps = listOf(storno["correction_role"], storno["corrects_header_id"], storno["tse_signing_status"])
                assertEquals(listOf("REVERSAL", "$original", "SIGNED"), stamps)
            }
        }

    @Test
    fun `F5 a correction whose Storno-Eigenbeleg render fails books nothing`() =
        scenario {
            val original = deposit("10.00")
            val before = observe()
            docs.failOn(1)
            val refusal =
                refusalOf {
                    kassenbuch().createCorrection(
                        admin(),
                        DEVICE,
                        original,
                        KassenbuchDto.CorrectEntryRequestDto(reason = "Betrag falsch", correctedEntry = depositRequest("12.00", documentId = null)),
                    )
                }
            assertEquals(RENDER_FAULT, refusal)
            assertEquals(delta(eigenbelegCalls = 1, audit = listOf("CORRECT_CASH_BOOK_ENTRY|FAILED|FAILED|$RENDER_FAULT_REASON")), observe() - before)
        }

    @Test
    fun `F6 a tip payout refused after the render leaves its PDF file, no Eigenbeleg row and no payout row`() =
        scenario { client ->
            val zBon = fixture.close(client)
            clock.at("2026-03-03T09:00")
            val before = observe()
            val refusal = refusalOf { kassenbuch().payOutEmployeeTip(admin(), UNKNOWN_DEVICE, zBon.id, tipPayout("2.00")) }
            assertEquals(notATill(), refusal)
            assertEquals(
                delta(
                    eigenbelegCalls = 1,
                    files = 1,
                    audit = listOf("PAY_OUT_EMPLOYEE_TIP|FAILED|FAILED|${notATillReason()}"),
                ),
                observe() - before,
            )
        }

    @Test
    fun `F6 a tip-payout reversal refused after the render leaves its PDF file, no Storno-Eigenbeleg row and no payout row`() =
        scenario { client ->
            val zBon = fixture.close(client)
            clock.at("2026-03-03T09:00")
            val payout = kassenbuch().payOutEmployeeTip(admin(), DEVICE, zBon.id, tipPayout("2.00"))
            val before = observe()
            val refusal =
                refusalOf {
                    kassenbuch().reverseEmployeeTipPayout(
                        admin(),
                        UNKNOWN_DEVICE,
                        zBon.id,
                        payout.kassenbuchHeaderId!!,
                        ZBonDto.ReverseTipPayoutRequestDto(reason = "falscher Betrag"),
                    )
                }
            assertEquals(notATill(), refusal)
            assertEquals(
                delta(
                    eigenbelegCalls = 1,
                    files = 1,
                    audit = listOf("REVERSE_EMPLOYEE_TIP_PAYOUT|FAILED|FAILED|${notATillReason()}"),
                ),
                observe() - before,
            )
        }

    // ── F7–F8: a cancelled request around the TSE call ───────────────────────────────────────────

    /**
     * The hold is non-cancellable on purpose: it models a blocking device call, which does not stop
     * when its caller is cancelled. Everything above the device (the real `TseService` layer, the
     * signer, the audit) runs as in production.
     */
    @Test
    fun `F7 a request cancelled while the TSE call runs writes the outcome once the call returns`() =
        scenario {
            val documentId = receipt()
            val hold = HoldingDevice.Hold()
            device.hold = hold
            val before = observe()
            val ended = cancelledWhile(hold) { kassenbuch().createEntry(admin(), DEVICE, depositRequest("10.00", documentId)) }
            assertTrue(ended.jobCancelled, "the request's job was cancelled")
            // No suspension point after the device call checks the cancellation: the request returns its reply.
            assertEquals("returned", ended.outcome)
            val entryId = run { lastHeaderId() }
            assertEquals(
                delta(headers = 1, lines = 1, deviceCalls = 2, audit = listOf("CREATE_CASH_BOOK_ENTRY|SUCCESS|$entryId")),
                observe() - before,
            )
            run {
                val entry = header(entryId)
                assertEquals(listOf("SIGNED", "true"), listOf(entry["tse_signing_status"], (entry["tse_transaction_id"] != null).toString()))
            }
        }

    /**
     * Fiscal slice 4, lead rulings 4 and 8: from the commit to the recorded outcome `createSignedEntry`
     * runs under `NonCancellable`, so the committed entry is signed although its request was cancelled,
     * and the request's `CREATE_CASH_BOOK_ENTRY` audit row is SUCCESS. Base left the entry PENDING with
     * no device call and no queue row, and wrote a FAILED row naming the cancellation.
     */
    @Test
    fun `F8 a request cancelled after the entry committed and before the TSE call still signs it and audits SUCCESS`() =
        scenario {
            val documentId = receipt()
            val before = observe()
            val ended = cancelledBySeam { kassenbuch().createEntry(admin(), DEVICE, depositRequest("10.00", documentId)) }
            assertTrue(ended.jobCancelled, "the request's job was cancelled")
            val entryId = run { lastHeaderId() }
            run {
                val entry = header(entryId)
                assertEquals(listOf("SIGNED", "$documentId"), listOf(entry["tse_signing_status"], entry["linked_document_id"]))
                assertTrue(entry["tse_transaction_id"] != null, "the signed TSE transaction is linked")
                assertEquals(0, count("tse_signing_queue"), "no queue row")
            }
            // No suspension point after the NonCancellable span checks the cancellation: the request returns its reply.
            assertEquals("returned", ended.outcome)
            assertEquals(
                delta(headers = 1, lines = 1, deviceCalls = 2, audit = listOf("CREATE_CASH_BOOK_ENTRY|SUCCESS|$entryId")),
                observe() - before,
            )
        }

    /**
     * The transfer's twin of F8: both legs committed, cancelled before the fiscal leg's TSE call. Fiscal slice 4,
     * lead rulings 4 and 8: transfer create and reversal run the span from the commit to the recorded outcome under
     * `NonCancellable`, so the Ladenkasse leg is signed although the request was cancelled, and the transfer's
     * `CREATE_CASH_TRANSFER` audit row is SUCCESS. Base left that leg PENDING with no device call and no queue row,
     * and wrote a FAILED row naming the cancellation.
     */
    @Test
    fun `F8b a transfer cancelled after its legs committed and before the fiscal leg's TSE call still signs that leg and audits SUCCESS`() =
        scenario {
            val before = observe()
            var response: CashBookDto.TransferResponseDto? = null
            val ended =
                cancelledBySeam {
                    transfers().createTransfer(admin(), DEVICE, transfer(ladenkasse(), tresorId, "10.00")).also { response = it }
                }
            assertTrue(ended.jobCancelled, "the request's job was cancelled")
            assertCancelledTransferSigned(fiscalLeg = run { lastHeaderId() - 1 }, tresorLeg = run { lastHeaderId() })
            // No suspension point after the NonCancellable span checks the cancellation: the request returns its reply.
            assertEquals("returned", ended.outcome)
            assertEquals(
                delta(
                    headers = 2,
                    lines = 2,
                    documents = 2,
                    eigenbelegCalls = 2,
                    files = 2,
                    deviceCalls = 2,
                    audit = listOf("CREATE_CASH_TRANSFER|SUCCESS|${checkNotNull(response).transferId}"),
                ),
                observe() - before,
            )
        }

    /** F8b for the reversal (ruling 4 names transfer create and reversal): the Storno pair's Ladenkasse leg is signed. */
    @Test
    fun `F8c a transfer reversal cancelled after its legs committed still signs its Ladenkasse leg and audits SUCCESS`() =
        scenario {
            val original = transfers().createTransfer(admin(), DEVICE, transfer(ladenkasse(), tresorId, "10.00"))
            val before = observe()
            var response: CashBookDto.TransferResponseDto? = null
            val ended =
                cancelledBySeam {
                    transfers().reverseTransfer(admin(), DEVICE, original.transferId, "Falsch gebucht").also { response = it }
                }
            assertTrue(ended.jobCancelled, "the request's job was cancelled")
            assertCancelledTransferSigned(fiscalLeg = run { lastHeaderId() - 1 }, tresorLeg = run { lastHeaderId() })
            assertEquals("returned", ended.outcome)
            assertEquals(
                delta(
                    headers = 2,
                    lines = 2,
                    documents = 2,
                    eigenbelegCalls = 2,
                    files = 2,
                    deviceCalls = 2,
                    audit = listOf("REVERSE_CASH_TRANSFER|SUCCESS|${checkNotNull(response).transferId}"),
                ),
                observe() - before,
            )
        }

    /** The Ladenkasse leg [fiscalLeg] SIGNED with its TSE transaction, the Tresor leg [tresorLeg] not applicable, no queue row. */
    private fun assertCancelledTransferSigned(
        fiscalLeg: Long,
        tresorLeg: Long,
    ) = run {
        val fiscal = header(fiscalLeg)
        assertEquals("SIGNED", fiscal["tse_signing_status"], "the Ladenkasse leg")
        assertTrue(fiscal["tse_transaction_id"] != null, "the signed TSE transaction is linked")
        assertEquals("NOT_APPLICABLE", header(tresorLeg)["tse_signing_status"], "the Tresor leg")
        assertEquals(0, count("tse_signing_queue"), "no queue row")
    }

    // ── F9: the Kassenminus guard ────────────────────────────────────────────────────────────────

    @Test
    fun `F9 a Kassenminus refusal of an entry and of a transfer writes nothing and renders nothing`() =
        scenario {
            val documentId = receipt()
            val before = observe()
            val entry =
                refusalOf {
                    kassenbuch().createEntry(
                        admin(),
                        DEVICE,
                        KassenbuchDto.CreateKassenbuchEntryRequestDto(
                            entryType = KassenbuchEntryType.CASH_WITHDRAWAL,
                            lines = listOf(KassenbuchDto.EntryLineDto(vatRate = "0", amount = "1000.00")),
                            belegtext = "Bankeinzahlung",
                            belegDatum = today(),
                            documentId = documentId,
                        ),
                    )
                }
            val transfer = refusalOf { transfers().createTransfer(admin(), DEVICE, transfer(ladenkasse(), tresorId, "1000.00")) }
            assertTrue(entry.startsWith("KASSENBUCH_INSUFFICIENT_CASH (409): "), entry)
            assertTrue(transfer.startsWith("KASSENBUCH_INSUFFICIENT_CASH (409): "), transfer)
            assertEquals(
                delta(
                    audit =
                        listOf(
                            "CREATE_CASH_BOOK_ENTRY|FAILED|FAILED|ERROR: PosException: ${entry.substringAfter("): ")}",
                            "CREATE_CASH_TRANSFER|FAILED|FAILED|ERROR: PosException: ${transfer.substringAfter("): ")}",
                        ),
                ),
                observe() - before,
            )
        }

    // ── the day every case starts from ──────────────────────────────────────────────────────────

    /**
     * Shop 1 with a NORMAL/QUEUE TSE, one tipped cash sale of anna on 2026-03-02 (the fixture's admin,
     * terminal and tenders), the Ladenkasse funded 100.00 and a Tresor funded 50.00; [block] runs at 12:00.
     */
    private fun scenario(block: suspend (HttpClient) -> Unit) {
        val cache = DeviceCacheState.takeAndReset()
        try {
            testDbApp(setupData = {
                db = it
                seed()
            }, overrides = listOf(overrides)) { client, _ ->
                try {
                    clock.at("2026-03-02T12:00")
                    block(client)
                } finally {
                    restore()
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
        tresorId = fixture.createBook("Tresor")
        fixture.fund(tresorId, "50.00")
        runBlocking { ShopConfigurationManager.refreshConfiguration() }
    }

    private suspend fun restore() {
        ShopConfigurationManager.setTseConfig(
            TseConfigDto.TseConfig(mode = TseMode.DISABLED, timeAdminPin = "86420", failureBehavior = TseFailureBehavior.QUEUE),
        )
        ShopConfigurationManager.refreshConfiguration()
    }

    // ── calls and requests ──────────────────────────────────────────────────────────────────────

    /** `<code> (<HTTP status>): <message>` of the [PosException] [call] throws, or `<class>: <message>` of anything else. */
    private suspend fun refusalOf(call: suspend () -> Any?): String {
        try {
            call()
        } catch (e: PosException) {
            return "${e.code.name} (${e.httpStatus.value}): ${e.message}"
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            return "${e::class.simpleName}: ${e.message}"
        }
        fail("the call succeeded")
    }

    /**
     * How a request run in its own coroutine ended: `returned` or `cancelled`, whether its job was
     * cancelled, and the [CancellationException] the request ended with (null when it returned).
     */
    private data class Ended(
        val outcome: String,
        val jobCancelled: Boolean,
        val cancellation: CancellationException? = null,
    )

    /**
     * Runs [call] in its own coroutine; once the device holds its `finishTransaction`, cancels that
     * coroutine's job, then releases the device and waits for the coroutine to end.
     */
    private suspend fun cancelledWhile(
        hold: HoldingDevice.Hold,
        call: suspend () -> Any?,
    ): Ended =
        coroutineScope {
            var outcome = "returned"
            val job =
                launch(Dispatchers.Default) {
                    try {
                        call()
                    } catch (e: CancellationException) {
                        outcome = "cancelled"
                        throw e
                    }
                }
            hold.entered.await()
            job.cancel()
            hold.release.complete(Unit)
            job.join()
            Ended(outcome, job.isCancelled)
        }

    /**
     * Runs [call] in its own coroutine and arms [CancellingConfig] with that coroutine's job, which the
     * seam cancels between the commit and the TSE call; waits for the coroutine to end.
     */
    private suspend fun cancelledBySeam(call: suspend () -> Any?): Ended =
        coroutineScope {
            var outcome = "returned"
            var cancellation: CancellationException? = null
            val job =
                launch(Dispatchers.Default, start = CoroutineStart.LAZY) {
                    try {
                        call()
                    } catch (e: CancellationException) {
                        outcome = "cancelled"
                        cancellation = e
                        throw e
                    }
                }
            docs.phase1Reached = false
            config.cancel = job
            job.start()
            job.join()
            check(config.cancel == null) { "the seam never fired" }
            Ended(outcome, job.isCancelled, cancellation)
        }

    /** A signed CASH_DEPOSIT of [amount] into the Ladenkasse with a fresh receipt; returns its header id. */
    private suspend fun deposit(
        amount: String,
        documentId: Long = receipt(),
    ): Long =
        kassenbuch()
            .createEntry(admin(), DEVICE, depositRequest(amount, documentId))
            .entries
            .single()
            .id

    private fun depositRequest(
        amount: String,
        documentId: Long?,
    ) = KassenbuchDto.CreateKassenbuchEntryRequestDto(
        entryType = KassenbuchEntryType.CASH_DEPOSIT,
        lines = listOf(KassenbuchDto.EntryLineDto(vatRate = "0", amount = amount)),
        belegtext = "Wechselgeld",
        belegDatum = today(),
        documentId = documentId,
    )

    private fun transfer(
        from: Long,
        to: Long,
        amount: String,
    ) = CashBookDto.CreateTransferRequestDto(from, to, amount, today(), note = "Abschöpfung")

    private fun tipPayout(amount: String) = ZBonDto.CreateTipPayoutRequestDto(employeeId = fixture.waiters.getValue("anna").toString(), amount = amount)

    private suspend fun expectedCash(): BigDecimal = BigDecimal(kassenbuch().getCashCountExpectation().expectedCash)

    /** A receipt as an upload leaves it: a file under the document root plus its row. */
    private fun receipt(): Long {
        receipts += 1
        val name = "receipt-$receipts.pdf"
        val bytes = "%PDF-1.4 $name".toByteArray()
        File(docRoot, "2026/03/$name").apply {
            parentFile.mkdirs()
            writeBytes(bytes)
        }
        return run {
            ClosingDocuments(db.seed)
                .create(
                    filename = name,
                    fileType = "RECEIPT",
                    filePath = "2026/03/$name",
                    fileSize = bytes.size.toLong(),
                    uploadedAt = currentTimeStamp(),
                    uploadedBy = UUID.fromString(admin()),
                    contentHash = "failure-$name",
                ).id
        }
    }

    /** The failure audit row's `reason` for [notATill]. */
    private fun notATillReason() = "ERROR: PosException: $NOT_A_TILL"

    private fun notATill() = "CARD_TERMINAL_NOT_FOUND (404): $NOT_A_TILL"

    private fun admin(): String =
        run {
            db.seed
                .employeeByUsername("admin")
                .id
                .toString()
        }

    private fun ladenkasse(): Long = db.sql.long("SELECT id FROM cash_book WHERE is_fiscal = TRUE")

    private fun kassenbuch(): KassenbuchService = koin()

    private fun transfers(): CashBookTransferService = koin()

    private inline fun <reified T : Any> koin(): T = GlobalContext.get().get()

    @Suppress("DEPRECATION")
    private fun today(): String = currentTimeStamp().date.let { "%02d.%02d.%04d".format(it.dayOfMonth, it.monthNumber, it.year) }

    // ── what a case observes ────────────────────────────────────────────────────────────────────

    /** Everything a case compares, at one moment. */
    private data class Observation(
        val headers: Int,
        val lines: Int,
        val documents: Int,
        val unlinkedEigenbelege: Int,
        val payouts: Int,
        val lockedHeaders: Int,
        val closes: Int,
        val eigenbelegCalls: Int,
        val files: Int,
        val deviceCalls: Int,
        val audit: List<String>,
    ) {
        /** What changed since [before]; `audit` holds the rows added since. */
        operator fun minus(before: Observation) =
            Observation(
                headers - before.headers,
                lines - before.lines,
                documents - before.documents,
                unlinkedEigenbelege - before.unlinkedEigenbelege,
                payouts - before.payouts,
                lockedHeaders - before.lockedHeaders,
                closes - before.closes,
                eigenbelegCalls - before.eigenbelegCalls,
                files - before.files,
                deviceCalls - before.deviceCalls,
                audit.drop(before.audit.size),
            )
    }

    private fun delta(
        headers: Int = 0,
        lines: Int = 0,
        documents: Int = 0,
        unlinkedEigenbelege: Int = 0,
        payouts: Int = 0,
        lockedHeaders: Int = 0,
        closes: Int = 0,
        eigenbelegCalls: Int = 0,
        files: Int = 0,
        deviceCalls: Int = 0,
        audit: List<String> = emptyList(),
    ) = Observation(headers, lines, documents, unlinkedEigenbelege, payouts, lockedHeaders, closes, eigenbelegCalls, files, deviceCalls, audit)

    private fun observe(): Observation =
        run {
            Observation(
                headers = count("kassenbuch_header"),
                lines = count("kassenbuch_line_item"),
                documents = count("documents"),
                unlinkedEigenbelege =
                    count(
                        "documents WHERE file_type = 'EIGENBELEG' AND id NOT IN " +
                            "(SELECT linked_document_id FROM kassenbuch_header WHERE linked_document_id IS NOT NULL)",
                    ),
                payouts = count("employee_tip_payout"),
                lockedHeaders = count("kassenbuch_header WHERE is_locked = TRUE"),
                closes = count("cash_book_close"),
                eigenbelegCalls = docs.calls.get(),
                files = docRoot.walk().count { it.isFile },
                deviceCalls = recording.calls().size,
                // `<operation>|SUCCESS|<entity_id>`, or `<operation>|FAILED|<entity_id>|<reason>` verbatim, by id.
                audit =
                    TableDump(db.sql)
                        .dump("transaction_audit_log", listOf("operation", "reason", "entity_id"), "id")
                        .lines()
                        .drop(1)
                        .filter { it.isNotEmpty() }
                        .map { line ->
                            val (operation, reason, entityId) = line.split("|", limit = 3)
                            if (reason == "Success") "$operation|SUCCESS|$entityId" else "$operation|FAILED|$entityId|$reason"
                        },
            )
        }

    /** Rows matching `FROM <from>`; needs an ambient transaction. */
    private fun count(from: String): Int =
        db.sql.query("SELECT COUNT(*) FROM $from", emptyArray()) { rs ->
            rs.next()
            rs.getInt(1)
        }

    /** The columns of header [id] the cases read, as text (NULL as null); needs an ambient transaction. */
    private fun header(id: Long): Map<String, String?> =
        db.sql.query(
            "SELECT beleg_nr, correction_role, corrects_header_id, tse_signing_status, tse_transaction_id, linked_document_id FROM kassenbuch_header WHERE id = $id",
            emptyArray(),
        ) { rs ->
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
     * The production [KassenbuchDocuments] ([delegate]) with one armed fault: the n-th Eigenbeleg
     * (`renderEigenbeleg`) after [failOn] throws [RENDER_FAULT]'s exception before it renders or writes anything. It also
     * notes when an entry's transaction checks its document ([phase1Reached]), the seam [CancellingConfig] waits for.
     */
    private class FaultingDocuments : KassenbuchDocuments {
        lateinit var delegate: KassenbuchDocuments
        val calls = AtomicInteger()

        @Volatile var phase1Reached = false

        @Volatile private var failAt: Int? = null

        fun failOn(n: Int) {
            failAt = calls.get() + n
        }

        /**
         * Counted and faulted: every writer renders its Eigenbeleg here, outside any transaction.
         */
        override suspend fun renderEigenbeleg(content: EigenbelegContent): RenderedEigenbeleg {
            fault()
            return delegate.renderEigenbeleg(content)
        }

        /** Passed through: an Eigenbeleg is counted (and faulted) once, at its render. */
        override fun recordEigenbeleg(rendered: RenderedEigenbeleg): Long = delegate.recordEigenbeleg(rendered)

        /** Counts one Eigenbeleg; the armed one throws [RENDER_FAULT]'s exception before anything is rendered or written. */
        private fun fault() {
            val n = calls.incrementAndGet()
            if (n == failAt) {
                failAt = null
                throw PosException(PosErrorCode.INTERNAL_ERROR, HttpStatusCode.InternalServerError, "Eigenbeleg render failed (test fault)")
            }
        }

        override suspend fun renderZBonReport(zBon: ZBonDto.ZBonResponseDto): RenderedDocument = delegate.renderZBonReport(zBon)

        override fun recordZBonReport(
            rendered: RenderedDocument,
            employeeId: UUID,
            kassenbuchHeaderId: Long?,
        ): Long = delegate.recordZBonReport(rendered, employeeId, kassenbuchHeaderId)

        override suspend fun copyDocument(
            sourceDocumentId: Long,
            copiedBy: UUID,
        ): Long = delegate.copyDocument(sourceDocumentId, copiedBy)

        override suspend fun documentBytes(documentId: Long): ByteArray = delegate.documentBytes(documentId)

        override fun documentExists(documentId: Long): Boolean {
            phase1Reached = true
            return delegate.documentExists(documentId)
        }

        override fun linkedDocumentOf(documentId: Long?): DocumentSummaryDto? = delegate.linkedDocumentOf(documentId)

        override fun storedZBonReportId(linkedDocumentIds: List<Long>): Long? = delegate.storedZBonReportId(linkedDocumentIds)

        override fun zBonReportPdf(zBon: ZBonDto.ZBonResponseDto): ByteArray = delegate.zBonReportPdf(zBon)

        override fun kassenmeldungPdf(data: ShopConfigurationDto.KassenMeldungResponseDto): ByteArray = delegate.kassenmeldungPdf(data)
    }

    /**
     * The production configuration manager with the document root at [root]. While [cancel] holds a
     * request's job, the first `getTseMode` after [docs] saw that request's transaction check a document
     * cancels that job (the request's own, not the context's: inside a `NonCancellable` block the
     * context's job is `NonCancellable`, and cancelling it would do nothing) and then checks the
     * calling context, so base's cancellable phase 2 stops there. In `createSignedEntry` and in a
     * transfer that read is `KassenbuchTseSigner.sign`'s, after the commit and before the TSE call.
     */
    private class CancellingConfig(
        private val docs: FaultingDocuments,
        private val root: () -> File,
    ) : IShopConfigurationManager by ShopConfigurationManager {
        @Volatile var cancel: Job? = null

        override suspend fun getDocumentStoragePath(): String = root().absolutePath

        override suspend fun getTseMode(): TseMode {
            val mode = ShopConfigurationManager.getTseMode()
            val job = cancel
            if (job != null && docs.phase1Reached) {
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
        /** One held call: [entered] completes when it starts, it signs once [release] completes. */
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
            // A device call in flight is not interrupted by the caller's cancellation: it returns when the device answers.
            return withContext(NonCancellable) {
                held.release.await()
                delegate.finishTransaction(transactionNumber, processData, clientId, processType)
            }
        }
    }

    private companion object {
        const val DEVICE = "failure-device"
        const val UNKNOWN_DEVICE = "no-such-device"
        const val NOT_A_TILL = "Client '$UNKNOWN_DEVICE' is not a registered POS terminal and cannot perform fiscal (TSE) operations"

        const val RENDER_FAULT = "INTERNAL_ERROR (500): Eigenbeleg render failed (test fault)"

        /** The failure audit row's `reason` for the render fault. */
        const val RENDER_FAULT_REASON = "ERROR: PosException: Eigenbeleg render failed (test fault)"
    }
}
