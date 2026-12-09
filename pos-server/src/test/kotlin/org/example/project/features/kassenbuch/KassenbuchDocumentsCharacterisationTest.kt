package org.example.project.features.kassenbuch

import io.ktor.client.request.bearerAuth
import io.ktor.client.request.get
import io.ktor.client.statement.bodyAsBytes
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import kotlinx.coroutines.runBlocking
import org.apache.pdfbox.Loader
import org.apache.pdfbox.text.PDFTextStripper
import org.example.project.core.config.IShopConfigurationManager
import org.example.project.core.config.ShopConfigurationManager
import org.example.project.core.domain.dto.kassenbuch.CashBookDto
import org.example.project.core.domain.dto.kassenbuch.KassenbuchDto
import org.example.project.core.domain.dto.report.ZBonDto
import org.example.project.core.domain.dto.setup.ShopConfigurationDto
import org.example.project.core.domain.enums.kassenbuch.KassenbuchEntryType
import org.example.project.features.bill.data.service.BillNumberTracker
import org.example.project.features.document.data.service.DocumentManagementServiceImpl
import org.example.project.features.document.data.service.KassenbuchDocumentsImpl
import org.example.project.features.document.data.service.PdfGenerationServiceImpl
import org.example.project.features.document.domain.mapper.toSummaryDto
import org.example.project.features.document.domain.models.DocumentRecord
import org.example.project.features.document.domain.models.GeneratedPdfFile
import org.example.project.features.document.domain.models.NewDocument
import org.example.project.features.document.domain.repository.DocumentRecordRepository
import org.example.project.features.document.domain.service.DocumentManagementService
import org.example.project.features.document.domain.service.PdfGenerationService
import org.example.project.features.kassenbuch.data.repository.KassenbuchRecordRepositoryImpl
import org.example.project.features.kassenbuch.domain.repository.KassenbuchRecordRepository
import org.example.project.features.kassenbuch.domain.service.CashBookCloseService
import org.example.project.features.kassenbuch.domain.service.CashBookTransferService
import org.example.project.features.kassenbuch.domain.service.KassenbuchDocuments
import org.example.project.features.kassenbuch.domain.service.KassenbuchService
import org.example.project.features.zBon.domain.service.ZBonService
import org.example.project.features.zBon.mapper.zBonDisplayName
import org.example.project.infrastructure.errors.PosException
import org.example.project.pdf.generator.generateKassenmeldungPdfBytes
import org.example.project.pdf.generator.generateZBonReportPdfBytes
import org.example.project.testutils.TestAuthHelper
import org.example.project.testutils.seed.SeededTippedDay.Sale
import org.example.project.testutils.seed.TestDbScope
import org.example.project.testutils.seed.closing.ClosingTippedDay
import org.example.project.testutils.seed.closing.documentRow
import org.example.project.testutils.seed.closing.header
import org.example.project.testutils.seed.closing.headers
import org.example.project.testutils.seed.closing.linkDocument
import org.example.project.testutils.seed.firstShop
import org.example.project.testutils.seed.kassenbuchEntry
import org.example.project.testutils.seed.testDbApp
import org.example.project.testutils.testJson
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
import java.sql.SQLException
import java.util.Collections
import java.util.UUID
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFails
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * Pins how the fiscal Kassenbuch and Z-Bon code reaches the accounting document services, per call
 * site: the Eigenbeleg and Z-Bon report arguments, whether each call runs inside the caller's
 * transaction (and which calls share one), the stored `Document` row and the entry it is linked to,
 * the text of the PDF on disk, the stored/regenerated Z-Bon download, the linked-document summary on
 * the entry detail, the "document not found" refusals and the Kassenmeldung PDF route.
 *
 * Everything runs on the production Koin graph of `testApp`. Only the two accounting services are
 * replaced, by recorders wrapping the real implementations that write into a temporary document
 * root, so the test does not depend on how the fiscal services receive them.
 */
@DisplayName("Kassenbuch and Z-Bon document call sites (characterisation)")
@Tag("testdb")
class KassenbuchDocumentsCharacterisationTest {
    private val deviceId = "kdc-device"
    private lateinit var db: TestDbScope
    private val fixture by lazy { ClosingTippedDay(db.seed, deviceId, "KDC") }

    /** anna: 3.00 cash + 2.00 card tips; bert: 4.00 cash. The drawer holds 47.00 cash. */
    private val day = listOf(Sale("anna", "3.00"), Sale("anna", "2.00", byCard = true), Sale("bert", "4.00"))

    /** One call into an accounting document service. */
    private data class Call(
        val text: String,
        val inTransaction: Boolean,
        val transaction: Int?,
        var documentId: Long? = null,
    )

    private class Rig(
        val root: File,
        private val engine: () -> org.example.project.db.DatabaseEngine,
    ) {
        val calls: MutableList<Call> = Collections.synchronizedList(mutableListOf())

        /** The engine's transaction open on this thread, or null (the H2 test asked Exposed's transaction manager). */
        fun currentTransaction(): Any? = engine().driver.currentTransaction()

        fun record(text: String): Call {
            val tx = currentTransaction()
            return Call(text, tx != null, tx?.let { System.identityHashCode(it) }).also { calls += it }
        }

        fun snapshot(): List<Call> = synchronized(calls) { calls.toList() }
    }

    private class RecordingPdf(
        private val real: PdfGenerationService,
        private val rig: Rig,
    ) : PdfGenerationService by real {
        /** The render half: recorded as `render eigenbeleg(…)`, outside any transaction where production is right. */
        override suspend fun renderEigenbelegPdf(
            belegNr: String,
            date: String,
            entryType: String,
            amount: String,
            description: String,
            employeeId: UUID,
            correctsBelegNr: String?,
            correctsDate: String?,
            reason: String?,
        ): GeneratedPdfFile {
            val text =
                "eigenbeleg(belegNr=$belegNr, date=$date, entryType=$entryType, amount=$amount, description=$description, " +
                    "employeeId=$employeeId, correctsBelegNr=$correctsBelegNr, correctsDate=$correctsDate, reason=$reason)"
            rig.record("render $text")
            return real.renderEigenbelegPdf(belegNr, date, entryType, amount, description, employeeId, correctsBelegNr, correctsDate, reason).also {
                rendered[it.relativePath] = text
            }
        }

        /** The record half: recorded as `record eigenbeleg(…)` (the rendered file's content), with the new row's id. */
        override fun recordGeneratedPdf(
            file: GeneratedPdfFile,
            documentType: String,
            employeeId: UUID,
        ): DocumentRecord {
            val text =
                renderedZBon[file.relativePath]?.let { "zBonReport(zbonNummer=$it, employeeId=$employeeId)" }
                    ?: rendered[file.relativePath]
                    ?: "$documentType(${file.filename})"
            val call = rig.record("record $text")
            return real.recordGeneratedPdf(file, documentType, employeeId).also { call.documentId = it.id }
        }

        /** The content text of each rendered file, by its relative path, for the record half's line. */
        private val rendered = Collections.synchronizedMap(mutableMapOf<String, String>())

        /** The Z-Nr of each rendered Z-Bon report, by its relative path, for the record half's line. */
        private val renderedZBon = Collections.synchronizedMap(mutableMapOf<String, Long>())

        /** The Z-Bon report's render half: recorded as `render zBonReport(…)`, outside any transaction where production is right. */
        override suspend fun renderZBonReportPdf(zBon: ZBonDto.ZBonResponseDto): GeneratedPdfFile {
            rig.record("render zBonReport(zbonNummer=${zBon.zbonNummer})")
            return real.renderZBonReportPdf(zBon).also { renderedZBon[it.relativePath] = zBon.zbonNummer }
        }
    }

    private class RecordingDocuments(
        private val real: DocumentManagementService,
        private val rig: Rig,
    ) : DocumentManagementService by real {
        override suspend fun copyDocument(
            sourceDocumentId: Long,
            copiedBy: UUID,
        ): Long {
            val call = rig.record("copyDocument(source=$sourceDocumentId, copiedBy=$copiedBy)")
            return real.copyDocument(sourceDocumentId, copiedBy).also { call.documentId = it }
        }

        override suspend fun getDocumentFile(id: Long): File {
            rig.record("getDocumentFile(id=$id)")
            return real.getDocumentFile(id)
        }
    }

    @AfterEach
    fun reset() = BillNumberTracker.clearAll()

    // ── Z-Bon closing: in-closing tip payouts, drawer count, report ──────────────────────────────

    @Test
    fun `the closing books its Eigenbelege inside the closing transaction and the Z-Bon report after it`() =
        scenario { rig, client ->
            val response =
                fixture.closeWith(
                    client,
                    ZBonDto.CreateZBonRequestDto(
                        countedAmount = "37.00",
                        tipPayouts = listOf(ZBonDto.CreateTipPayoutRequestDto(anna(), "5.00"), ZBonDto.CreateTipPayoutRequestDto(bert(), "4.00")),
                    ),
                )
            assertEquals(HttpStatusCode.Created, response.status, response.bodyAsText())
            val zBon = testJson.decodeFromString(ZBonDto.ZBonResponseDto.serializer(), response.bodyAsText())

            val calls = rig.snapshot()
            assertEquals(
                listOf(
                    "render eigenbeleg(belegNr=<YM>-0002, date=<TODAY>, entryType=Trinkgeld-Auszahlung, amount=-5,00 EUR, description=Auszahlung Trinkgeld (Arbeitnehmer) an <ANNA> im Kassenabschluss Z-Bon Nr. 1, employeeId=<ADMIN>, correctsBelegNr=null, correctsDate=null, reason=null)",
                    "render eigenbeleg(belegNr=<YM>-0003, date=<TODAY>, entryType=Trinkgeld-Auszahlung, amount=-4,00 EUR, description=Auszahlung Trinkgeld (Arbeitnehmer) an <BERT> im Kassenabschluss Z-Bon Nr. 1, employeeId=<ADMIN>, correctsBelegNr=null, correctsDate=null, reason=null)",
                    "render eigenbeleg(belegNr=<YM>-0004, date=<TODAY>, entryType=Kassendifferenz Minus, amount=-1,00 EUR, description=Kassenzählung zum <TODAY>: gezählt 37,00 EUR, Soll 38,00 EUR (Buch 0,00 + Bareinnahmen 47,00 - Trinkgeld-Auszahlung 9,00), employeeId=<ADMIN>, correctsBelegNr=null, correctsDate=null, reason=null)",
                    "record eigenbeleg(belegNr=<YM>-0002, date=<TODAY>, entryType=Trinkgeld-Auszahlung, amount=-5,00 EUR, description=Auszahlung Trinkgeld (Arbeitnehmer) an <ANNA> im Kassenabschluss Z-Bon Nr. 1, employeeId=<ADMIN>, correctsBelegNr=null, correctsDate=null, reason=null)",
                    "record eigenbeleg(belegNr=<YM>-0003, date=<TODAY>, entryType=Trinkgeld-Auszahlung, amount=-4,00 EUR, description=Auszahlung Trinkgeld (Arbeitnehmer) an <BERT> im Kassenabschluss Z-Bon Nr. 1, employeeId=<ADMIN>, correctsBelegNr=null, correctsDate=null, reason=null)",
                    "record eigenbeleg(belegNr=<YM>-0004, date=<TODAY>, entryType=Kassendifferenz Minus, amount=-1,00 EUR, description=Kassenzählung zum <TODAY>: gezählt 37,00 EUR, Soll 38,00 EUR (Buch 0,00 + Bareinnahmen 47,00 - Trinkgeld-Auszahlung 9,00), employeeId=<ADMIN>, correctsBelegNr=null, correctsDate=null, reason=null)",
                    "render zBonReport(zbonNummer=1)",
                    "record zBonReport(zbonNummer=1, employeeId=<ADMIN>)",
                ),
                calls.map { normalise(it.text) },
            )
            // The report is linked to the closing's aggregate CASH_SALE entry, read by plain SQL after the closing: the
            // link is a SQL write now, and no entity the closing cached may have written a stale value over it.
            val reportDocumentId = assertNotNull(calls.last().documentId)
            run {
                val aggregate = db.headers().single { it.isZbonAggregate }
                assertEquals(KassenbuchEntryType.CASH_SALE, aggregate.entryType)
                assertEquals(reportDocumentId, ZBonClosingFixture.linkedDocumentIdBySql(db, aggregate.id))
            }
            val (render, record) = calls.takeLast(2)
            // Lead ruling 6 (A″): every in-closing Eigenbeleg is rendered before the closing's transaction, with none
            // open, and its row recorded inside the closing's ONE transaction, in booking order.
            val eigenbelegRenders = calls.filter { it.text.startsWith("render eigenbeleg(") }
            val eigenbelege =
                calls.filter { it.text.startsWith("record eigenbeleg(") }.map { it.copy(text = it.text.removePrefix("record ")) }
            assertTrue(eigenbelegRenders.none { it.inTransaction }, "every in-closing Eigenbeleg is rendered with no transaction open")
            assertTrue(eigenbelege.all { it.inTransaction }, "every in-closing Eigenbeleg is recorded inside a transaction")
            assertEquals(1, eigenbelege.map { it.transaction }.distinct().size, "the Eigenbelege recorded inside ONE transaction, the closing's")
            // The report is best-effort and runs once the closing has committed: rendered with no transaction open,
            // then recorded (row and link) in a transaction of its own. Inside the closing, a failed statement of its
            // own aborted the closing on Postgres and the COMMIT became a silent ROLLBACK (SilentRollbackScenarios).
            assertFalse(render.inTransaction, "the Z-Bon report is rendered with no transaction open")
            assertTrue(record.inTransaction, "the Z-Bon report's row is recorded inside a transaction")
            assertTrue(record.transaction != eigenbelege.first().transaction, "the Z-Bon report is recorded after the closing's transaction")
            assertStoredAndLinked(rig, eigenbelege + record.copy(text = record.text.removePrefix("record ")))

            // The download returns the stored report, read through the document service outside any transaction.
            rig.calls.clear()
            val zBons = GlobalContext.get().get<ZBonService>()
            val reportId = assertNotNull(calls.last().documentId)
            val stored = runBlocking { zBons.getZBonPdfBytes(zBon.id) }
            assertContentEquals(storedFile(rig, reportId).readBytes(), stored)
            assertEquals(listOf("getDocumentFile(id=$reportId)" to false), rig.snapshot().map { it.text to it.inTransaction })

            // Without the file it regenerates from the closing itself.
            storedFile(rig, reportId).delete()
            val regenerated = runBlocking { zBons.getZBonPdfBytes(zBon.id) }
            val expected = generateZBonReportPdfBytes(runBlocking { zBons.getReportById(zBon.id, true) })
            assertEquals(textOf(expected), textOf(regenerated))
        }

    // ── The Z-Bon report port: link in the caller's transaction ──────────────────────────────────

    @Test
    fun `recordZBonReport links the stored report to the given entry in the caller's transaction`() =
        scenario { rig, _ ->
            fixture.fund(null, "100.00")
            val headerId = unlinkedHeader()
            rig.calls.clear()
            val documents = GlobalContext.get().get<KassenbuchDocuments>()

            val report = runBlocking { documents.renderZBonReport(ZBonClosingFixture.zBon(5)) }
            val (caller, documentId, linkedInside) =
                callerTransaction {
                    val caller = System.identityHashCode(rig.currentTransaction())
                    val id = documents.recordZBonReport(report, admin().let(UUID::fromString), headerId)
                    Triple(caller, id, ZBonClosingFixture.linkedDocumentIdBySql(db, headerId))
                }

            val (render, record) = rig.snapshot()
            assertEquals("render zBonReport(zbonNummer=5)", normalise(render.text))
            assertFalse(render.inTransaction, "the report is rendered with no transaction open")
            assertEquals("record zBonReport(zbonNummer=5, employeeId=<ADMIN>)", normalise(record.text))
            assertEquals(caller, record.transaction, "the report is stored in the caller's transaction")
            assertEquals(documentId, record.documentId)
            assertEquals(documentId, linkedInside, "the link is visible inside the caller's transaction")
            assertEquals(documentId, ZBonClosingFixture.linkedDocumentIdBySql(db, headerId), "and it committed with it")
            assertStoredAndLinked(rig, listOf(record.copy(text = record.text.removePrefix("record "))))
        }

    @Test
    fun `a caller that fails after storing the report rolls back the row and the link with it`() =
        scenario { _, _ ->
            fixture.fund(null, "100.00")
            val headerId = unlinkedHeader()
            val documents = GlobalContext.get().get<KassenbuchDocuments>()
            val report = runBlocking { documents.renderZBonReport(ZBonClosingFixture.zBon(9)) }
            val before = documentCount()

            // The link must join the caller's transaction: written on its own, it would survive this rollback (or,
            // with the row not yet committed, fail with a foreign-key error instead of the caller's own failure).
            val failure =
                assertFailsWith<IllegalStateException> {
                    callerTransaction {
                        documents.recordZBonReport(report, admin().let(UUID::fromString), headerId)
                        error("the caller fails after storing its report")
                    }
                }
            assertEquals("the caller fails after storing its report", failure.message)

            run {
                assertEquals(before, documentCount(), "the report row rolled back with its caller")
                assertEquals(null, ZBonClosingFixture.linkedDocumentIdBySql(db, headerId), "and so did the link")
            }
        }

    @Test
    fun `a failing link rolls the document row back with it`() =
        scenario { _, _ ->
            fixture.fund(null, "100.00")
            val headerId = unlinkedHeader()
            val koin = GlobalContext.get()
            val real = KassenbuchRecordRepositoryImpl(db.engine)
            val failingLink =
                object : KassenbuchRecordRepository by real {
                    override fun setLinkedDocument(
                        headerId: Long,
                        documentId: Long,
                    ): Boolean = throw SQLException("link refused")
                }
            val documents = KassenbuchDocumentsImpl(koin.get(), koin.get(), db.seed.repository(), failingLink)
            val report = runBlocking { documents.renderZBonReport(ZBonClosingFixture.zBon(6)) }
            val before = documentCount()

            assertFails { callerTransaction { documents.recordZBonReport(report, admin().let(UUID::fromString), headerId) } }

            run {
                assertEquals(before, documentCount(), "the report row rolled back with the failed link")
                assertEquals(null, ZBonClosingFixture.linkedDocumentIdBySql(db, headerId))
            }
        }

    // ── After the closing: tip payout and its Storno ─────────────────────────────────────────────

    @Test
    fun `a tip payout and its reversal each render their Eigenbeleg outside a transaction and record it in one`() =
        scenario { rig, client ->
            val zBon = fixture.close(client)
            rig.calls.clear()

            val paid = fixture.payOut(client, zBon.id, anna(), "5.00")
            assertEquals(HttpStatusCode.Created, paid.status, paid.bodyAsText())
            val payout = testJson.decodeFromString(ZBonDto.TipPayoutResponseDto.serializer(), paid.bodyAsText())
            val reversed = fixture.reverse(client, zBon.id, payout.kassenbuchHeaderId!!)
            assertEquals(HttpStatusCode.Created, reversed.status, reversed.bodyAsText())

            val calls = rig.snapshot()
            val payoutBeleg =
                "eigenbeleg(belegNr=<YM>-0002, date=<TODAY>, entryType=Trinkgeld-Auszahlung, amount=-5,00 EUR, description=Auszahlung Trinkgeld (Arbeitnehmer) an <ANNA> aus Z-Bon Nr. ${zBon.zbonNummer}, employeeId=<ADMIN>, correctsBelegNr=null, correctsDate=null, reason=null)"
            val stornoBeleg =
                "eigenbeleg(belegNr=STORNO-<YM>-0002, date=<TODAY>, entryType=Korrektur, amount=+5,00 EUR, description=Storno Trinkgeld-Auszahlung an <ANNA>, employeeId=<ADMIN>, correctsBelegNr=<YM>-0002, correctsDate=<TODAY>, reason=falscher Mitarbeiter)"
            // Each rendered with no transaction open, then recorded in one (fiscal slice 4, lead ruling 2).
            assertEquals(
                listOf("render $payoutBeleg" to false, "record $payoutBeleg" to true, "render $stornoBeleg" to false, "record $stornoBeleg" to true),
                calls.map { normalise(it.text) to it.inTransaction },
            )
            assertStoredAndLinked(rig, calls.filter { it.text.startsWith("record ") })
        }

    // ── Geldtransit between two non-fiscal books, and its Storno pair ────────────────────────────

    @Test
    fun `a transfer and its reversal render one Eigenbeleg per leg outside a transaction and record both in the legs' transaction`() =
        scenario { rig, _ ->
            val tresorA = fixture.createBook("Tresor A")
            val tresorB = fixture.createBook("Tresor B")
            fixture.fund(tresorA, "100.00")
            val transfers = GlobalContext.get().get<CashBookTransferService>()

            val transfer =
                runBlocking {
                    transfers.createTransfer(admin(), deviceId, CashBookDto.CreateTransferRequestDto(tresorA, tresorB, "40.00", today(), note = "Wechselgeld"))
                }
            val created = rig.snapshot()
            rig.calls.clear()
            runBlocking { transfers.reverseTransfer(admin(), deviceId, transfer.transferId, "falscher Betrag") }
            val reversal = rig.snapshot()

            val outLeg =
                "eigenbeleg(belegNr=<YM>-0002, date=<TODAY>, entryType=Geldtransit (Abgang), amount=-40,00 EUR, description=Geldtransit an Tresor B (Beleg <YM>-0001). Wechselgeld, employeeId=<ADMIN>, correctsBelegNr=null, correctsDate=null, reason=null)"
            val inLeg =
                "eigenbeleg(belegNr=<YM>-0001, date=<TODAY>, entryType=Geldtransit (Zugang), amount=+40,00 EUR, description=Geldtransit von Tresor A (Beleg <YM>-0002). Wechselgeld, employeeId=<ADMIN>, correctsBelegNr=null, correctsDate=null, reason=null)"
            val outStorno =
                "eigenbeleg(belegNr=<YM>-0003, date=<TODAY>, entryType=Geldtransit (Zugang), amount=+40,00 EUR, description=Storno zu Beleg-Nr. <YM>-0002, employeeId=<ADMIN>, correctsBelegNr=<YM>-0002, correctsDate=<TODAY>, reason=falscher Betrag)"
            val inStorno =
                "eigenbeleg(belegNr=<YM>-0002, date=<TODAY>, entryType=Geldtransit (Abgang), amount=-40,00 EUR, description=Storno zu Beleg-Nr. <YM>-0001, employeeId=<ADMIN>, correctsBelegNr=<YM>-0001, correctsDate=<TODAY>, reason=falscher Betrag)"
            // Both rendered with no transaction open, then both recorded in the legs' locked transaction (fiscal slice 4,
            // lead ruling 1): the legs and their documents stay all-or-nothing.
            assertEquals(
                listOf("render $outLeg" to false, "render $inLeg" to false, "record $outLeg" to true, "record $inLeg" to true),
                created.map { normalise(it.text) to it.inTransaction },
            )
            assertEquals(
                listOf("render $outStorno" to false, "render $inStorno" to false, "record $outStorno" to true, "record $inStorno" to true),
                reversal.map { normalise(it.text) to it.inTransaction },
            )
            listOf(created, reversal).forEach { legs ->
                assertEquals(
                    1,
                    legs
                        .filter { it.inTransaction }
                        .map { it.transaction }
                        .distinct()
                        .size,
                    "both rows in one transaction",
                )
            }
            assertStoredAndLinked(rig, (created + reversal).filter { it.text.startsWith("record ") })
        }

    // ── Kassensturz of a non-fiscal book ─────────────────────────────────────────────────────────

    @Test
    fun `closing a non-fiscal book renders the difference Eigenbeleg outside a transaction and records it in the close transaction`() =
        scenario { rig, _ ->
            val tresor = fixture.createBook("Tresor")
            fixture.fund(tresor, "100.00")

            runBlocking { GlobalContext.get().get<CashBookCloseService>().close(admin(), tresor, BigDecimal("90.00")) }

            val calls = rig.snapshot()
            val difference =
                "eigenbeleg(belegNr=<YM>-0002, date=<TODAY>, entryType=Kassendifferenz Minus, amount=-10,00 EUR, description=Kassensturz Tresor zum <TODAY>: gezählt 90,00 EUR, Buch 100,00 EUR, employeeId=<ADMIN>, correctsBelegNr=null, correctsDate=null, reason=null)"
            // Rendered with no transaction open, then recorded in the close's locked transaction (fiscal slice 4, lead
            // ruling 1): the difference entry, its document, the period lock and the close row stay all-or-nothing.
            assertEquals(
                listOf("render $difference" to false, "record $difference" to true),
                calls.map { normalise(it.text) to it.inTransaction },
            )
            assertStoredAndLinked(rig, calls.filter { it.text.startsWith("record ") })
        }

    // ── Kassenbuch correction: Storno-Eigenbeleg + copy of the original's document ──────────────

    @Test
    fun `a correction renders its Storno-Eigenbeleg outside a transaction, records it in one and copies the original document outside one`() =
        scenario { rig, _ ->
            fixture.fund(null, "100.00")
            val originalDoc = uploadedDocument(rig, "original.pdf")
            val kassenbuch = GlobalContext.get().get<KassenbuchService>()
            val original = runBlocking { kassenbuch.createEntry(admin(), deviceId, expense("20.00", originalDoc)) }
            val originalId = headerIdOf(original.belegNr)

            runBlocking {
                kassenbuch.createCorrection(
                    admin(),
                    deviceId,
                    originalId,
                    KassenbuchDto.CorrectEntryRequestDto(reason = "Tippfehler", correctedEntry = expense("25.00", null)),
                )
            }

            val calls = rig.snapshot()
            val storno =
                "eigenbeleg(belegNr=STORNO-<YM>-0002, date=<TODAY>, entryType=Korrektur, amount=+20,00 EUR, " +
                    "description=Storno zu Beleg-Nr. <YM>-0002, employeeId=<ADMIN>, correctsBelegNr=<YM>-0002, " +
                    "correctsDate=<TODAY>, reason=Tippfehler)"
            assertEquals(
                listOf(
                    "render $storno" to false,
                    "record $storno" to true,
                    "copyDocument(source=$originalDoc, copiedBy=<ADMIN>)" to false,
                ),
                calls.map { normalise(it.text) to it.inTransaction },
            )
            run {
                val corrected = db.headers().filter { it.correctsHeaderId == originalId }
                assertEquals(2, corrected.size, "reversal and re-entry")
                assertEquals(setOf(calls[1].documentId, calls[2].documentId), corrected.map { it.linkedDocumentId }.toSet())
            }
            assertStoredAndLinked(rig, calls.subList(1, 2))
        }

    // ── Drawer count outside a closing ───────────────────────────────────────────────────────────

    @Test
    fun `a drawer count renders its difference Eigenbeleg outside a transaction and records it in one`() =
        scenario { rig, _ ->
            fixture.fund(null, "100.00")

            runBlocking { GlobalContext.get().get<KassenbuchService>().recordCashCount(admin(), deviceId, KassenbuchDto.CashCountRequestDto("150.00")) }

            val calls = rig.snapshot()
            val difference =
                "eigenbeleg(belegNr=<YM>-0002, date=<TODAY>, entryType=Kassendifferenz Plus, amount=+3,00 EUR, description=Kassenzählung zum <TODAY>: gezählt 150,00 EUR, Soll 147,00 EUR (Buch 100,00 + unverbuchte Bareinnahmen 47,00), employeeId=<ADMIN>, correctsBelegNr=null, correctsDate=null, reason=null)"
            assertEquals(listOf("render $difference" to false, "record $difference" to true), calls.map { normalise(it.text) to it.inTransaction })
            assertStoredAndLinked(rig, calls.drop(1))
        }

    // ── Linked document on the entry detail; "document not found" refusals ───────────────────────

    @Test
    fun `entry detail carries the linked document summary and missing documents are refused`() =
        scenario { rig, _ ->
            fixture.fund(null, "100.00")
            val doc = uploadedDocument(rig, "beleg.pdf")
            val kassenbuch = GlobalContext.get().get<KassenbuchService>()
            val entry = runBlocking { kassenbuch.createEntry(admin(), deviceId, expense("12.00", doc)) }
            val headerId = headerIdOf(entry.belegNr)

            val detail = runBlocking { kassenbuch.getGroupedEntryDetail(headerId) }
            val expectedSummary = document(doc).toSummaryDto()
            assertEquals(expectedSummary, detail.linkedDocument)
            assertEquals(doc, detail.linkedDocument?.id)
            assertEquals(true, detail.hasLinkedDocuments)

            val missing = 987_654L
            val onCreate = assertFailsWith<PosException> { runBlocking { kassenbuch.createEntry(admin(), deviceId, expense("1.00", missing)) } }
            assertEquals(HttpStatusCode.NotFound to "Document not found: $missing", onCreate.httpStatus to onCreate.message)

            val alreadyLinked = assertFailsWith<PosException> { runBlocking { kassenbuch.linkDocument(admin(), deviceId, headerId, missing) } }
            assertEquals(
                HttpStatusCode.NotFound to "Kassenbuch entry $headerId already has a linked document (id=$doc)",
                alreadyLinked.httpStatus to alreadyLinked.message,
            )

            val unlinked = unlinkedHeader()
            val onLink = assertFailsWith<PosException> { runBlocking { kassenbuch.linkDocument(admin(), deviceId, unlinked, missing) } }
            assertEquals(HttpStatusCode.NotFound to "PDF document not found: $missing", onLink.httpStatus to onLink.message)

            val onReplace = assertFailsWith<PosException> { runBlocking { kassenbuch.replaceDocument(admin(), deviceId, headerId, missing) } }
            assertEquals(HttpStatusCode.NotFound to "PDF document not found: $missing", onReplace.httpStatus to onReplace.message)
            assertEquals(doc, db.seed.header(headerId).linkedDocumentId, "a refused replace keeps the link")
        }

    // ── Kassenmeldung PDF route ──────────────────────────────────────────────────────────────────

    @Test
    fun `the Kassenmeldung PDF route answers a PDF attachment of the Kassenmeldung record`() =
        scenario { _, client ->
            val token = TestAuthHelper.loginAs(client, "admin", deviceId = deviceId)
            val shopId = db.seed.firstShop().shopId

            val pdf = client.get("/api/v1/config/$shopId/kassen-meldung/pdf") { bearerAuth(token) }
            assertEquals(HttpStatusCode.OK, pdf.status, pdf.bodyAsText())
            assertEquals(ContentType.Application.Pdf, pdf.headers[HttpHeaders.ContentType]?.let { ContentType.parse(it).withoutParameters() })
            assertEquals("attachment; filename=\"kassenmeldung.pdf\"", pdf.headers[HttpHeaders.ContentDisposition])

            val data = client.get("/api/v1/config/$shopId/kassen-meldung") { bearerAuth(token) }
            assertEquals(HttpStatusCode.OK, data.status, data.bodyAsText())
            val record = testJson.decodeFromString(ShopConfigurationDto.KassenMeldungResponseDto.serializer(), data.bodyAsText())
            val text = textOf(pdf.bodyAsBytes())
            assertEquals(textOf(generateKassenmeldungPdfBytes(record)), text)
            assertTrue("Test Shop" in text, text)
        }

    // ── rig ──────────────────────────────────────────────────────────────────────────────────────

    private fun scenario(check: suspend io.ktor.server.testing.ApplicationTestBuilder.(Rig, io.ktor.client.HttpClient) -> Unit) {
        val root = Files.createTempDirectory("kassenbuch-documents").toFile()
        val rig = Rig(root) { db.engine }
        try {
            testDbApp(setupData = {
                db = it
                fixture.seed(day)
            }, overrides = listOf(recorders(rig))) { client, _ -> check(rig, client) }
        } finally {
            root.deleteRecursively()
        }
    }

    /**
     * Replaces the two accounting services by recorders around the real ones, writing under [Rig.root].
     * Loaded with the production modules, so the eagerly built Z-Bon scheduler chain gets them too.
     */
    private fun recorders(rig: Rig): Module {
        val storage =
            object : IShopConfigurationManager by ShopConfigurationManager {
                override suspend fun getDocumentStoragePath(): String = rig.root.absolutePath
            }
        return module {
            single<PdfGenerationService> { RecordingPdf(PdfGenerationServiceImpl(get(), get(), storage), rig) }
            single<DocumentManagementService> {
                RecordingDocuments(
                    DocumentManagementServiceImpl(
                        get(),
                        get(),
                        get(),
                        get(),
                        get(),
                        get(),
                        storage,
                        get(),
                        get(),
                        get(),
                        get(),
                        get(),
                        get(),
                        get(),
                        get(),
                    ),
                    rig,
                )
            }
        }
    }

    /** Each recorded document exists as stored PDF, is linked to exactly one entry, and its text names that entry. */
    private fun assertStoredAndLinked(
        rig: Rig,
        calls: List<Call>,
    ) {
        calls.forEach { call ->
            val id = assertNotNull(call.documentId, "no document for ${call.text}")
            val (fileType, mediaType, active) = document(id).let { Triple(it.fileType, it.mediaType, it.isActive) }
            val zBonReport = call.text.startsWith("zBonReport")
            assertEquals(if (zBonReport) "ZBON_REPORT" else "EIGENBELEG", fileType, call.text)
            assertEquals("application/pdf", mediaType)
            assertTrue(active)
            val linked = db.headers().filter { it.linkedDocumentId == id }.map { it.belegNr }
            assertEquals(1, linked.size, "document $id is linked to exactly one entry")
            val text = textOf(storedFile(rig, id).readBytes())
            if (!zBonReport) {
                val belegNr = call.text.substringAfter("belegNr=").substringBefore(",")
                assertTrue(belegNr in text, "Eigenbeleg text names $belegNr: $text")
                assertTrue(call.text.substringAfter("amount=").substringBefore(",") in text || "amount=" !in call.text, text)
                assertTrue(
                    call.text
                        .substringAfter("description=")
                        .substringBefore(", employeeId=")
                        .take(30) in text.replace("\n", " "),
                    text,
                )
                if (call.text.contains("correctsBelegNr=null")) {
                    assertEquals(belegNr, linked.single(), "an ordinary Eigenbeleg carries its own entry's number")
                }
            }
        }
    }

    private fun storedFile(
        rig: Rig,
        documentId: Long,
    ): File = File(rig.root, document(documentId).filePath)

    /** A document as an upload would leave it: a row plus its file under the document root. */
    private fun uploadedDocument(
        rig: Rig,
        name: String,
    ): Long {
        val relative = "2026/10/$name"
        File(rig.root, relative).apply {
            parentFile.mkdirs()
            writeBytes("%PDF-1.4 $name".toByteArray())
        }
        return db.seed.documentRow(NewDocument(name, "INVOICE", relative, 16L, currentTimeStamp(), db.seed.employeeByUsername("admin").id, "hash-$name"))
    }

    private fun unlinkedHeader(): Long =
        run {
            val shop = db.seed.firstShop()
            val fiscal = db.seed.fiscalBook(shop.shopId)
            db.seed
                .kassenbuchEntry(
                    shopId = shop.shopId,
                    employeeId = db.seed.employeeByUsername("admin").id,
                    headerData =
                        KassenbuchDto.KassenbuchData(
                            entryType = KassenbuchEntryType.CASH_DEPOSIT,
                            belegNr = "KDC-UNLINKED-1",
                            vorzBetrag = "1.00",
                            belegDatum = today(),
                            belegtext = "ohne Beleg",
                            cashBookId = fiscal.id,
                        ),
                    lineItemsData = listOf(KassenbuchDto.LineItemData(vorzBetrag = "1.00", ustSatz = null)),
                )
        }

    private fun expense(
        gross: String,
        documentId: Long?,
    ) = KassenbuchDto.CreateKassenbuchEntryRequestDto(
        entryType = KassenbuchEntryType.CASH_EXPENSE,
        lines = listOf(KassenbuchDto.EntryLineDto(vatRate = "19", amount = gross)),
        belegtext = "Büromaterial",
        belegDatum = today(),
        documentId = documentId,
    )

    private fun headerIdOf(belegNr: String): Long = db.sql.long("SELECT id FROM kassenbuch_header WHERE beleg_nr = ?", belegNr)

    private fun admin(): String =
        db.seed
            .employeeByUsername("admin")
            .id
            .toString()

    private fun documentCount(): Long = db.sql.long("SELECT count(*) FROM documents")

    private fun document(id: Long): DocumentRecord = db.seed.read { db.seed.repository<DocumentRecordRepository>().findById(id) } ?: error("no document $id")

    /** Runs [block] in one write transaction of the app's engine: the fiscal caller's transaction (the H2 test's `dbQuery`). */
    private fun <T> callerTransaction(block: () -> T): T = runBlocking { db.engine.transactor.run(write = true, block = block) }

    private fun anna() = fixture.waiters.getValue("anna").toString()

    private fun bert() = fixture.waiters.getValue("bert").toString()

    private fun displayName(id: UUID): String =
        db.seed.read {
            db.seed
                .repository<org.example.project.features.employee.domain.repository.EmployeeRepository>()
                .getEmployeeById(id)!!
                .zBonDisplayName()
        }

    @Suppress("DefaultLocale")
    private fun today(): String = currentTimeStamp().date.let { String.format("%02d.%02d.%04d", it.dayOfMonth, it.monthNumber, it.year) }

    @Suppress("DefaultLocale")
    private fun yearMonth(): String = currentTimeStamp().date.let { String.format("%04d-%02d", it.year, it.monthNumber) }

    private fun normalise(text: String): String =
        text
            .replace(today(), "<TODAY>")
            .replace(yearMonth(), "<YM>")
            .replace(admin(), "<ADMIN>")
            .replace(nameOf(anna()), "<ANNA>")
            .replace(nameOf(bert()), "<BERT>")

    private fun nameOf(id: String): String = displayName(UUID.fromString(id))

    private fun textOf(bytes: ByteArray): String = Loader.loadPDF(bytes).use { PDFTextStripper().getText(it) }
}
