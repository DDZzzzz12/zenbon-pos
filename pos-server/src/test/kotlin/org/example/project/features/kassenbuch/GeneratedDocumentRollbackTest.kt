package org.example.project.features.kassenbuch

import kotlinx.coroutines.runBlocking
import org.example.project.core.config.IShopConfigurationManager
import org.example.project.core.config.ShopConfigurationManager
import org.example.project.core.domain.dto.report.ZBonDto
import org.example.project.db.Transactor
import org.example.project.features.document.domain.repository.DocumentRecordRepository
import org.example.project.features.document.domain.service.DocumentManagementService
import org.example.project.features.document.domain.service.PdfGenerationService
import org.example.project.features.kassenbuch.domain.models.EigenbelegContent
import org.example.project.features.kassenbuch.domain.service.KassenbuchDocuments
import org.example.project.testutils.atStoredPrecision
import org.example.project.testutils.generateEigenbeleg
import org.example.project.testutils.seed.TestDbScope
import org.example.project.testutils.seed.closing.header
import org.example.project.testutils.seed.testDbApp
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import org.koin.core.context.GlobalContext
import org.koin.core.module.Module
import org.koin.dsl.module
import java.io.File
import java.nio.file.Files
import java.security.MessageDigest
import java.util.UUID
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * A generated Eigenbeleg or Z-Bon report is stored in the **caller's** transaction: it commits or
 * rolls back with the fiscal entry it belongs to, and a Z-Bon report stored for an entry the same
 * transaction created is linked to it in that transaction.
 *
 * The caller's transaction is a write transaction of the app's engine (`Transactor.run`), as every fiscal caller's is;
 * the port's repository calls join it.
 *
 * Storage goes to a temporary root through a Koin override of [IShopConfigurationManager], the trick
 * `KassenbuchDocumentsCharacterisationTest` uses; the PDF service itself is the production binding. The override
 * also notes, for every storage-root lookup (the render asks for the root right before it writes the file), whether
 * a transaction of the engine was open on the calling thread ([storageLookups]).
 *
 * The port's two halves: `renderEigenbeleg` writes the file and no row, `recordEigenbeleg` writes the row in the
 * caller's transaction.
 */
@DisplayName("Generated fiscal documents share the caller's transaction")
@Tag("testdb")
class GeneratedDocumentRollbackTest {
    private lateinit var db: TestDbScope

    /** One entry per storage-root lookup: whether a transaction of the engine was open on the calling thread. */
    private val storageLookups = CopyOnWriteArrayList<Boolean>()

    private fun storageAt(root: File): Module {
        val storage =
            object : IShopConfigurationManager by ShopConfigurationManager {
                override suspend fun getDocumentStoragePath(): String {
                    storageLookups += db.engine.transactor.isInTransaction()
                    return root.absolutePath
                }
            }
        return module { single<IShopConfigurationManager> { storage } }
    }

    private fun scenario(check: (File) -> Unit) {
        val root = Files.createTempDirectory("generated-documents").toFile()
        try {
            testDbApp(
                setupData = {
                    db = it
                    db.seed.shop()
                    db.seed.admin()
                },
                overrides = listOf(storageAt(root)),
            ) { _, _ -> check(root) }
        } finally {
            root.deleteRecursively()
        }
    }

    private fun pdf(): PdfGenerationService = GlobalContext.get().get()

    private fun documents(): KassenbuchDocuments = GlobalContext.get().get()

    private fun admin(): UUID = db.seed.employeeByUsername("admin").id

    private fun documentCount(): Long = db.sql.long("SELECT count(*) FROM documents")

    private fun document(id: Long) = db.seed.read { db.seed.repository<DocumentRecordRepository>().findById(id) } ?: error("no document $id")

    /** Runs [block] in one write transaction of the app's engine: the fiscal caller's transaction. */
    private fun <T> callerTransaction(block: () -> T): T = runBlocking { db.engine.transactor.run(write = true, block = block) }

    private suspend fun eigenbeleg(employeeId: UUID) =
        pdf().generateEigenbeleg(
            tx = GlobalContext.get().get<Transactor>(),
            belegNr = "2026-03-0007",
            date = "01.03.2026",
            entryType = "Kassendifferenz Minus",
            amount = "-1,00 EUR",
            description = "Kassenzählung",
            employeeId = employeeId,
            correctsBelegNr = null,
            correctsDate = null,
            reason = null,
        )

    private fun content(employeeId: UUID) =
        EigenbelegContent(
            belegNr = "2026-03-0009",
            date = "01.03.2026",
            entryType = "Storno Einlage",
            amount = "-5,00 EUR",
            description = "Storno: Einlage",
            employeeId = employeeId,
            correctsBelegNr = "2026-03-0004",
            correctsDate = "01.03.2026",
            reason = "Falsch gebucht",
        )

    private fun sha256(file: File): String = MessageDigest.getInstance("SHA-256").digest(file.readBytes()).joinToString("") { "%02x".format(it) }

    /** As `KassenbuchServiceReplaceDocumentTest` builds one, in the caller's transaction (the row builder joins it). */
    private fun newHeader(): Long = ZBonClosingFixture.header(db, "2026-03-0008")

    private fun zBon() =
        ZBonDto.ZBonResponseDto(
            id = 1,
            zbonNummer = 1,
            shopInfoId = 1,
            shopName = "Test Shop",
            employeeNumber = "ADM001",
            startTime = "2026-03-01T08:00:00",
            endTime = "2026-03-01T22:00:00",
            cancelledAmount = "0.00",
            totalRevenue = "10.00",
            openingBalance = "0.00",
            expenses = "0.00",
            closingBalance = "10.00",
            createdAt = "2026-03-01T22:00:00",
        )

    /**
     * The test helper's render-and-record ([generateEigenbeleg]) that commits, read back through the document service.
     * Its rollback twin was dropped: `recordEigenbeleg in a transaction that rolls back leaves no row` asserts the same
     * rollback through the production port and more (that case is also where a `Transactor.run` joined into the caller's
     * transaction is shown to roll back with it, since the Exposed bridge and its test were deleted in step 5 S6). This
     * case stays because no
     * `recordEigenbeleg` case reads an Eigenbeleg back through `DocumentManagementService` (uploader, link count).
     */
    @Test
    fun `an Eigenbeleg generated and committed is stored with its file`() {
        scenario { root ->
            val employeeId = admin()
            val before = documentCount()

            // The helper renders, then records in its own write transaction (the H2 test wrapped both in a `dbQuery`).
            val id = runBlocking { eigenbeleg(employeeId) }
            val response = runBlocking { GlobalContext.get().get<DocumentManagementService>().getDocumentById(id) }

            assertEquals(before + 1, documentCount())
            run {
                val row = document(id)
                assertEquals("EIGENBELEG", row.fileType)
                assertEquals("application/pdf", row.mediaType)
                assertEquals(true, row.isActive)
                assertEquals(response.filename, row.filename)
                val file = File(root, row.filePath)
                assertTrue(file.exists(), "the PDF is on disk under the storage root")
                assertEquals(row.fileSize, file.length())
            }
            assertEquals("EIGENBELEG", response.fileType)
            assertEquals("ADM001", response.uploadedBy)
            assertEquals(0, response.linkCount)
        }
    }

    @Test
    fun `a Z-Bon report stored for a Kassenbuch entry is linked to it in the caller's transaction`() {
        scenario { _ ->
            val employeeId = admin()

            val (headerId, documentId) =
                callerTransaction {
                    val header = newHeader()
                    val report = runBlocking { documents().renderZBonReport(zBon()) }
                    val documentId = documents().recordZBonReport(report, employeeId, header)
                    assertEquals(documentId, ZBonClosingFixture.linkedDocumentIdBySql(db, header), "the header now points at the report")
                    header to documentId
                }

            run {
                assertEquals("ZBON_REPORT", document(documentId).fileType)
                assertEquals(documentId, ZBonClosingFixture.linkedDocumentIdBySql(db, headerId), "and that link committed")
            }

            // Read back through the document service: the committed link counts and names the entry.
            val stored = runBlocking { GlobalContext.get().get<DocumentManagementService>().getDocumentById(documentId) }
            assertEquals("ZBON_REPORT", stored.fileType)
            assertEquals(1, stored.linkCount, "the Kassenbuch link counts")
            assertEquals(headerId, assertNotNull(stored.linkedKassenbuch).headerId)
            assertEquals("2026-03-0008", stored.linkedKassenbuch?.belegNr)
        }
    }

    @Test
    fun `renderEigenbeleg writes the file and no row, with no transaction open`() {
        scenario { root ->
            val employeeId = admin()
            val before = documentCount()
            storageLookups.clear()

            val rendered = runBlocking { documents().renderEigenbeleg(content(employeeId)) }

            assertEquals(listOf(false), storageLookups, "the file is written with no transaction open")
            assertEquals(before, documentCount(), "the render writes no documents row")
            assertEquals(content(employeeId), rendered.content, "the render carries the content it rendered")
            val file = File(root, rendered.relativePath)
            assertTrue(file.exists(), "the PDF is on disk under the storage root")
            assertEquals(rendered.filename, file.name)
            assertTrue(rendered.relativePath.startsWith("EIGENBELEGE/"), "the Eigenbeleg folder: ${rendered.relativePath}")
            assertEquals(file.length(), rendered.fileSize)
            assertEquals(sha256(file), rendered.contentHash)
        }
    }

    @Test
    fun `recordEigenbeleg in a transaction that rolls back leaves no row`() {
        scenario { root ->
            val employeeId = admin()
            val rendered = runBlocking { documents().renderEigenbeleg(content(employeeId)) }
            val before = documentCount()

            assertFailsWith<IllegalStateException> {
                callerTransaction {
                    val id = documents().recordEigenbeleg(rendered)
                    assertNotNull(db.seed.repository<DocumentRecordRepository>().findById(id), "visible in the caller's transaction")
                    error("boom")
                }
            }

            assertEquals(before, documentCount(), "the row rolled back with its caller")
            assertTrue(File(root, rendered.relativePath).exists(), "the rendered file stays behind, unrecorded")
        }
    }

    @Test
    fun `recordEigenbeleg stores the rendered file's row with the render's metadata`() {
        scenario { _ ->
            val employeeId = admin()
            val rendered = runBlocking { documents().renderEigenbeleg(content(employeeId)) }

            val id = callerTransaction { documents().recordEigenbeleg(rendered) }

            run {
                val row = document(id)
                assertEquals(rendered.filename, row.filename)
                assertEquals("EIGENBELEG", row.fileType)
                assertEquals(rendered.relativePath, row.filePath)
                assertEquals(rendered.fileSize, row.fileSize)
                assertEquals(rendered.uploadedAt.atStoredPrecision(), row.uploadedAt, "the render's time, at the column's precision")
                assertEquals(employeeId, row.uploadedBy)
                assertEquals(rendered.contentHash, row.contentHash)
                assertEquals("application/pdf", row.mediaType)
                assertEquals(true, row.isActive)
                assertEquals("NONE", row.processingStatus)
            }
        }
    }
}
