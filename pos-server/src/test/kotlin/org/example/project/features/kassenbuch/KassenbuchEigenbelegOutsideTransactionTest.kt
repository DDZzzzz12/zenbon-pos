package org.example.project.features.kassenbuch

import io.ktor.http.HttpStatusCode
import org.example.project.core.config.IShopConfigurationManager
import org.example.project.core.config.ShopConfigurationManager
import org.example.project.core.domain.dto.document.DocumentSummaryDto
import org.example.project.core.domain.dto.kassenbuch.KassenbuchDto
import org.example.project.core.domain.dto.report.ZBonDto
import org.example.project.core.domain.dto.setup.ShopConfigurationDto
import org.example.project.core.domain.enums.kassenbuch.KassenbuchEntryType
import org.example.project.core.error.PosErrorCode
import org.example.project.features.bill.data.service.BillNumberTracker
import org.example.project.features.document.data.service.KassenbuchDocumentsImpl
import org.example.project.features.document.data.service.PdfGenerationServiceImpl
import org.example.project.features.document.domain.service.PdfGenerationService
import org.example.project.features.kassenbuch.domain.models.EigenbelegContent
import org.example.project.features.kassenbuch.domain.models.RenderedDocument
import org.example.project.features.kassenbuch.domain.models.RenderedEigenbeleg
import org.example.project.features.kassenbuch.domain.service.KassenbuchDocuments
import org.example.project.features.kassenbuch.domain.service.KassenbuchService
import org.example.project.infrastructure.errors.PosException
import org.example.project.testutils.seed.SeededTippedDay.Sale
import org.example.project.testutils.seed.TestDbScope
import org.example.project.testutils.seed.closing.ClosingDocuments
import org.example.project.testutils.seed.closing.ClosingTippedDay
import org.example.project.testutils.seed.testDbApp
import org.example.project.utils.formatter.currentTimeStamp
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import org.koin.core.context.GlobalContext
import org.koin.core.module.Module
import org.koin.dsl.module
import java.io.File
import java.math.BigDecimal
import java.nio.file.Files
import java.util.Collections
import java.util.UUID
import kotlin.concurrent.thread
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

/**
 * The four Kassenbuch writers with one Eigenbeleg per entry (correction, cash count, cash tip payout, tip-payout
 * reversal) render it with **no** transaction open, then record its `documents` row inside the entry's own locked
 * transaction (follow-up 12, which replaced the two-commit shape of fiscal slice 4, lead ruling 2), so a refused entry
 * leaves no Eigenbeleg row behind; its file stays in the storage, unrecorded.
 *
 * [SpyingDocuments] wraps the production port; its render throws an [AssertionError] when a transaction is open, so
 * a writer that still renders inside one fails loudly instead of slipping past the spy. Every call is
 * counted in [SpyingDocuments.events], in order.
 */
@DisplayName("Kassenbuch Eigenbelege are rendered outside any transaction and recorded in their entry's")
@Tag("testdb")
class KassenbuchEigenbelegOutsideTransactionTest {
    private lateinit var db: TestDbScope

    private val deviceId = "keot-device"
    private val fixture by lazy { ClosingTippedDay(db.seed, deviceId, "KEOT") }
    private val spy = SpyingDocuments()

    @AfterEach
    fun reset() = BillNumberTracker.clearAll()

    // ── the Eigenbeleg is rendered with no transaction open ─────────────────────────────────────

    @Test
    fun `a correction renders its Storno-Eigenbeleg with no transaction open and records it in the entry's`() =
        scenario { _ ->
            val original = expense("20.00", uploadedDocument("original.pdf"))
            val replacement = uploadedDocument("replacement.pdf")
            spy.clear()
            kassenbuch().createCorrection(admin(), deviceId, original, correction(replacement))
            assertEquals(listOf("render", "record") + ENTRY_CHECKS + ENTRY_CHECKS, spy.events(), "the Storno, then the re-entry")
            spy.assertRecordedInTheEntrysTransaction()
        }

    @Test
    fun `a cash count renders its Eigenbeleg with no transaction open and records it in the entry's`() =
        scenario { _ ->
            fixture.fund(null, "100.00")
            spy.clear()
            kassenbuch().recordCashCount(admin(), deviceId, KassenbuchDto.CashCountRequestDto(countedAboveExpectation()))
            assertEquals(listOf("render", "record") + ENTRY_CHECKS, spy.events())
            spy.assertRecordedInTheEntrysTransaction()
        }

    @Test
    fun `a cash tip payout renders its Eigenbeleg with no transaction open and records it in the entry's`() =
        scenario { client ->
            val zBon = fixture.close(client)
            spy.clear()
            kassenbuch().payOutEmployeeTip(admin(), deviceId, zBon.id, tipPayout())
            assertEquals(listOf("render", "record") + ENTRY_CHECKS, spy.events())
            spy.assertRecordedInTheEntrysTransaction()
        }

    @Test
    fun `a tip-payout reversal renders its Storno-Eigenbeleg with no transaction open and records it in the entry's`() =
        scenario { client ->
            val zBon = fixture.close(client)
            val payout = kassenbuch().payOutEmployeeTip(admin(), deviceId, zBon.id, tipPayout())
            spy.clear()
            kassenbuch().reverseEmployeeTipPayout(admin(), deviceId, zBon.id, payout.kassenbuchHeaderId!!, reversal())
            assertEquals(listOf("render", "record") + ENTRY_CHECKS, spy.events())
            spy.assertRecordedInTheEntrysTransaction()
        }

    // ── its row is recorded in the entry's transaction: a refused entry leaves none ──────────────

    @Test
    fun `a correction whose Storno is refused leaves no Storno-Eigenbeleg row`() =
        scenario { _ ->
            val original = expense("20.00", uploadedDocument("original.pdf"))
            val replacement = uploadedDocument("replacement.pdf")
            assertNoRowWhenTheEntryIsRefused { kassenbuch().createCorrection(admin(), deviceId, original, correction(replacement)) }
        }

    @Test
    fun `a cash count whose entry is refused leaves no Eigenbeleg row`() =
        scenario { _ ->
            fixture.fund(null, "100.00")
            val counted = countedAboveExpectation()
            assertNoRowWhenTheEntryIsRefused { kassenbuch().recordCashCount(admin(), deviceId, KassenbuchDto.CashCountRequestDto(counted)) }
        }

    @Test
    fun `a cash tip payout whose entry is refused leaves no Eigenbeleg row and no payout row`() =
        scenario { client ->
            val zBon = fixture.close(client)
            val payouts = count("employee_tip_payout")
            assertNoRowWhenTheEntryIsRefused { kassenbuch().payOutEmployeeTip(admin(), deviceId, zBon.id, tipPayout()) }
            assertEquals(payouts, count("employee_tip_payout"))
        }

    @Test
    fun `a tip-payout reversal whose entry is refused leaves no Storno-Eigenbeleg row and no payout row`() =
        scenario { client ->
            val zBon = fixture.close(client)
            val payout = kassenbuch().payOutEmployeeTip(admin(), deviceId, zBon.id, tipPayout())
            val payouts = count("employee_tip_payout")
            assertNoRowWhenTheEntryIsRefused {
                kassenbuch().reverseEmployeeTipPayout(admin(), deviceId, zBon.id, payout.kassenbuchHeaderId!!, reversal())
            }
            assertEquals(payouts, count("employee_tip_payout"))
        }

    // ── a Beleg-Nr taken during the render: the Eigenbeleg is rendered again with the entry's own ────

    @Test
    fun `a cash count whose Beleg-Nr is taken during the render renders again and prints the entry's own number`() =
        scenario { _ ->
            fixture.fund(null, "100.00")
            val counted = countedAboveExpectation()
            spy.clear()
            val intruders = bookingAnIntruderOnRender(times = 1)
            val response = kassenbuch().recordCashCount(admin(), deviceId, KassenbuchDto.CashCountRequestDto(counted))
            assertPrintsItsOwnNumber(intruders, response.entryId!!, response.belegNr!!)
        }

    @Test
    fun `a cash tip payout whose Beleg-Nr is taken during the render renders again and prints the entry's own number`() =
        scenario { client ->
            val zBon = fixture.close(client)
            fixture.fund(null, "100.00")
            spy.clear()
            val intruders = bookingAnIntruderOnRender(times = 1)
            val response = kassenbuch().payOutEmployeeTip(admin(), deviceId, zBon.id, tipPayout())
            assertPrintsItsOwnNumber(intruders, response.kassenbuchHeaderId!!, response.belegNr!!)
        }

    @Test
    fun `a cash count whose Beleg-Nr is taken during five renders in a row is refused 409 and records nothing`() =
        scenario { _ ->
            fixture.fund(null, "100.00")
            val counted = countedAboveExpectation()
            spy.clear()
            val intruders = bookingAnIntruderOnRender(times = Int.MAX_VALUE)
            val headers = count("kassenbuch_header")
            val refusal = assertFailsWith<PosException> { kassenbuch().recordCashCount(admin(), deviceId, KassenbuchDto.CashCountRequestDto(counted)) }
            assertEquals(PosErrorCode.VALIDATION_FAILED to HttpStatusCode.Conflict, refusal.code to refusal.httpStatus)
            assertTrue(refusal.message!!.endsWith("changed while its Eigenbeleg was rendered; please try again"), refusal.message)
            assertEquals(5, spy.renderedBelegNrs.size, "five attempts")
            assertEquals(intruders, spy.renderedBelegNrs, "each render printed the number its intruder then took")
            assertEquals(emptyList(), spy.recordedIds(), "no Eigenbeleg row was recorded")
            assertEquals(headers + 5, count("kassenbuch_header"), "only the five intruders were booked")
        }

    // ── the spy ─────────────────────────────────────────────────────────────────────────────────

    /**
     * The production [KassenbuchDocuments] ([delegate]) that asserts where each Eigenbeleg half runs: the render with
     * no transaction open, the record inside one. The entry's own check of its document ([documentExists], in the
     * entry's locked transaction) is counted too, and refuses the document while [refuseDocuments] is set, which
     * fails the entry after its Eigenbeleg was recorded.
     */
    private inner class SpyingDocuments : KassenbuchDocuments {
        lateinit var delegate: KassenbuchDocuments

        @Volatile var refuseDocuments = false

        /** Runs first in every render while set, with the render's 1-based number; a render holds no lock, so it may book. */
        @Volatile var onRender: (suspend (Int) -> Unit)? = null

        /** The Beleg-Nr each render printed, in order. */
        val renderedBelegNrs: MutableList<String> = Collections.synchronizedList(mutableListOf())

        private val calls = Collections.synchronizedList(mutableListOf<String>())
        private val recordTransactions = Collections.synchronizedList(mutableListOf<Any>())
        private val entryTransactions = Collections.synchronizedList(mutableListOf<Any>())
        private val recordedIds = Collections.synchronizedList(mutableListOf<Long>())

        /** For each recorded id, whether a separate connection saw its row while the entry's transaction ran. */
        private val visibleToTheEntry = Collections.synchronizedList(mutableListOf<Boolean>())

        fun events(): List<String> = synchronized(calls) { calls.toList() }

        fun recordedIds(): List<Long> = synchronized(recordedIds) { recordedIds.toList() }

        fun clear() {
            calls.clear()
            recordTransactions.clear()
            entryTransactions.clear()
            recordedIds.clear()
            visibleToTheEntry.clear()
            renderedBelegNrs.clear()
            onRender = null
        }

        /** The one record ran in the first entry's transaction, and its row was not committed when the entry checked it. */
        fun assertRecordedInTheEntrysTransaction() {
            val record = recordTransactions.single()
            assertSame(record, entryTransactions.first(), "the Eigenbeleg row is recorded in the entry's transaction")
            assertEquals(listOf(false), visibleToTheEntry.take(1), "the recorded row commits with the entry, not before it")
        }

        override suspend fun renderEigenbeleg(content: EigenbelegContent): RenderedEigenbeleg {
            if (db.engine.driver.currentTransaction() != null) throw AssertionError("renderEigenbeleg ran inside a transaction")
            renderedBelegNrs += content.belegNr
            onRender?.invoke(renderedBelegNrs.size)
            calls += "render"
            return delegate.renderEigenbeleg(content)
        }

        override fun recordEigenbeleg(rendered: RenderedEigenbeleg): Long {
            val transaction = db.engine.driver.currentTransaction() ?: throw AssertionError("recordEigenbeleg ran outside a transaction")
            calls += "record"
            recordTransactions += transaction
            return delegate.recordEigenbeleg(rendered).also { recordedIds += it }
        }

        override fun documentExists(documentId: Long): Boolean {
            calls += "documentExists"
            entryTransactions += db.engine.driver.currentTransaction()!!
            recordedIds().lastOrNull()?.let { visibleToTheEntry += committed(it) }
            if (refuseDocuments) return false
            return delegate.documentExists(documentId)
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

        override fun linkedDocumentOf(documentId: Long?): DocumentSummaryDto? = delegate.linkedDocumentOf(documentId)

        override fun storedZBonReportId(linkedDocumentIds: List<Long>): Long? = delegate.storedZBonReportId(linkedDocumentIds)

        override fun zBonReportPdf(zBon: ZBonDto.ZBonResponseDto): ByteArray = delegate.zBonReportPdf(zBon)

        override fun kassenmeldungPdf(data: ShopConfigurationDto.KassenMeldungResponseDto): ByteArray = delegate.kassenmeldungPdf(data)

        /** Whether document [id] is visible to a fresh transaction on another thread, i.e. committed. */
        private fun committed(id: Long): Boolean {
            var found = false
            val reader = thread(isDaemon = true) { found = run { ClosingDocuments(db.seed).find(id) != null } }
            // Fail rather than hang if the reader is ever blocked behind the open transaction.
            reader.join(READER_TIMEOUT_MS)
            if (reader.isAlive) throw AssertionError("the committed-row check did not finish within ${READER_TIMEOUT_MS}ms")
            return found
        }
    }

    // ── rig ──────────────────────────────────────────────────────────────────────────────────────

    /**
     * Makes each of the next [times] renders book a deposit into the Ladenkasse first, which takes the Beleg-Nr the
     * render is about to print; returns the intruders' Beleg-Nrs, filled as they are booked.
     */
    private fun bookingAnIntruderOnRender(times: Int): List<String> {
        val intruders = Collections.synchronizedList(mutableListOf<String>())
        spy.onRender = { n ->
            if (n <= times) {
                val deposit =
                    KassenbuchDto.CreateKassenbuchEntryRequestDto(
                        entryType = KassenbuchEntryType.CASH_DEPOSIT,
                        lines = listOf(KassenbuchDto.EntryLineDto(vatRate = "0", amount = "1.00")),
                        belegtext = "Wechselgeld",
                        belegDatum = today(),
                        documentId = uploadedDocument("intruder-$n.pdf"),
                    )
                intruders += kassenbuch().createEntry(admin(), deviceId, deposit).belegNr
            }
        }
        return intruders
    }

    /**
     * One intruder took the number the first render printed; the second render printed the entry's own [belegNr], and
     * its row, the only one recorded, is the entry [headerId]'s document.
     */
    private fun assertPrintsItsOwnNumber(
        intruders: List<String>,
        headerId: Long,
        belegNr: String,
    ) {
        assertEquals(listOf(intruders.single(), belegNr), spy.renderedBelegNrs, "the first render's number went to the intruder")
        val recorded = spy.recordedIds().single()
        assertEquals(1, count("kassenbuch_header WHERE id = $headerId AND linked_document_id = $recorded AND beleg_nr = '$belegNr'"))
    }

    /**
     * Refuses the entry's document check, runs [call] and asserts what is left: the entry refused 404 "Document not
     * found", no new Kassenbuch entry, and no row of the Eigenbeleg recorded in its rolled-back transaction.
     */
    private suspend fun assertNoRowWhenTheEntryIsRefused(call: suspend () -> Any?) {
        val headers = count("kassenbuch_header")
        spy.clear()
        spy.refuseDocuments = true
        val refusal = assertFailsWith<PosException> { call() }
        spy.refuseDocuments = false
        assertEquals(PosErrorCode.RESOURCE_NOT_FOUND to HttpStatusCode.NotFound, refusal.code to refusal.httpStatus)
        assertTrue(refusal.message!!.startsWith("Document not found: "), refusal.message)
        assertEquals(listOf("render", "record", "documentExists"), spy.events())
        assertEquals(headers, count("kassenbuch_header"), "the refused entry wrote no Kassenbuch row")
        val rolledBack = spy.recordedIds().single()
        run { assertNull(ClosingDocuments(db.seed).find(rolledBack), "the Eigenbeleg row rolled back with the entry") }
    }

    private fun scenario(check: suspend io.ktor.server.testing.ApplicationTestBuilder.(io.ktor.client.HttpClient) -> Unit) {
        val root = Files.createTempDirectory("kassenbuch-eigenbeleg-outside").toFile()
        try {
            testDbApp(setupData = {
                db = it
                fixture.seed(listOf(Sale("anna", "3.00")))
            }, overrides = listOf(overrides(root))) { client, _ -> check(client) }
        } finally {
            root.deleteRecursively()
        }
    }

    /** The spy over the production port, and the PDF service writing under [root]. */
    private fun overrides(root: File): Module {
        val storage =
            object : IShopConfigurationManager by ShopConfigurationManager {
                override suspend fun getDocumentStoragePath(): String = root.absolutePath
            }
        return module {
            single<PdfGenerationService> { PdfGenerationServiceImpl(get(), get(), storage) }
            single<KassenbuchDocuments> { spy.also { it.delegate = KassenbuchDocumentsImpl(get(), get(), get(), get()) } }
        }
    }

    /** A signed CASH_EXPENSE of [gross] out of the Ladenkasse (funded first), linked to [documentId]; its header id. */
    private suspend fun expense(
        gross: String,
        documentId: Long,
    ): Long {
        fixture.fund(null, "100.00")
        return kassenbuch()
            .createEntry(admin(), deviceId, expenseRequest(gross, documentId))
            .entries
            .single()
            .id
    }

    private fun expenseRequest(
        gross: String,
        documentId: Long?,
    ) = KassenbuchDto.CreateKassenbuchEntryRequestDto(
        entryType = KassenbuchEntryType.CASH_EXPENSE,
        lines = listOf(KassenbuchDto.EntryLineDto(vatRate = "19", amount = gross)),
        belegtext = "Büromaterial",
        belegDatum = today(),
        documentId = documentId,
    )

    private fun correction(replacement: Long) =
        KassenbuchDto.CorrectEntryRequestDto(
            reason = "Tippfehler",
            correctedEntry = expenseRequest("25.00", null),
            replacementDocumentId = replacement,
        )

    private fun tipPayout() = ZBonDto.CreateTipPayoutRequestDto(employeeId = fixture.waiters.getValue("anna").toString(), amount = "1.00")

    private fun reversal() = ZBonDto.ReverseTipPayoutRequestDto(reason = "falscher Betrag")

    private suspend fun countedAboveExpectation(): String = BigDecimal(kassenbuch().getCashCountExpectation().expectedCash).add(BigDecimal.ONE).toPlainString()

    /** A document row as an upload leaves it. */
    private fun uploadedDocument(name: String): Long =
        run {
            ClosingDocuments(db.seed)
                .create(
                    filename = name,
                    fileType = "INVOICE",
                    filePath = "2026/10/$name",
                    fileSize = 16L,
                    uploadedAt = currentTimeStamp(),
                    uploadedBy = UUID.fromString(admin()),
                    contentHash = "keot-$name",
                ).id
        }

    private fun count(from: String): Int = db.sql.long("SELECT COUNT(*) FROM $from").toInt()

    private fun kassenbuch(): KassenbuchService = GlobalContext.get().get()

    private fun admin(): String =
        db.seed
            .employeeByUsername("admin")
            .id
            .toString()

    @Suppress("DefaultLocale")
    private fun today(): String = currentTimeStamp().date.let { String.format("%02d.%02d.%04d", it.dayOfMonth, it.monthNumber, it.year) }

    private companion object {
        /** How long the committed-row reader may take before the check fails instead of hanging. */
        const val READER_TIMEOUT_MS = 10_000L

        /**
         * What one entry's locked transaction asks of the port: the create's own "document exists" check, then the
         * link's. A refused check stops at the first.
         */
        val ENTRY_CHECKS = listOf("documentExists", "documentExists")
    }
}
