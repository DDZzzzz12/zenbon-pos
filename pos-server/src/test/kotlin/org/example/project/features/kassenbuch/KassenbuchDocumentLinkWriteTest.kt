package org.example.project.features.kassenbuch

import io.ktor.http.HttpStatusCode
import kotlinx.coroutines.runBlocking
import org.example.project.core.domain.dto.kassenbuch.KassenbuchDto
import org.example.project.core.domain.enums.kassenbuch.CorrectionRole
import org.example.project.core.domain.enums.kassenbuch.KassenbuchEntryType
import org.example.project.core.domain.enums.tse.TseSigningStatus
import org.example.project.core.error.PosErrorCode
import org.example.project.features.employee.domain.models.EmployeeRecord
import org.example.project.features.kassenbuch.data.repository.KassenbuchRecordRepositoryImpl
import org.example.project.features.kassenbuch.data.service.KassenbuchDocumentLinks
import org.example.project.features.kassenbuch.data.service.KassenbuchServiceImpl
import org.example.project.features.kassenbuch.domain.repository.KassenbuchRecordRepository
import org.example.project.features.setup.domain.models.ShopInfoRecord
import org.example.project.features.tse.domain.factory.TseServiceFactory
import org.example.project.infrastructure.errors.PosException
import org.example.project.testutils.seed.TestDbScope
import org.example.project.testutils.seed.closing.ClosingDocuments
import org.example.project.testutils.seed.closing.TableDump
import org.example.project.testutils.seed.closing.fiscalRows
import org.example.project.testutils.seed.closing.header
import org.example.project.testutils.seed.closing.kassenbuchServiceOf
import org.example.project.testutils.seed.closing.linkDocument
import org.example.project.testutils.seed.kassenbuchDocuments
import org.example.project.testutils.seed.kassenbuchTseSigner
import org.example.project.testutils.seed.tseVorgangSigner
import org.example.project.utils.formatter.currentTimeStamp
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import java.lang.reflect.Proxy
import java.math.BigDecimal
import java.sql.SQLException
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * `linkDocument`, `replaceDocument` and `unlinkDocument` of [KassenbuchServiceImpl] on records: one
 * `tx.run(write = true)` each, no `dbQuery`, no entity repository. Every refusal keeps its HTTP status, error code and
 * detail text, and leaves the entry's link as it was; every success returns the detail read after the write, so it
 * shows the document just linked, replaced or cleared.
 */
@Tag("testdb")
class KassenbuchDocumentLinkWriteTest {
    private lateinit var db: TestDbScope

    private lateinit var shop: ShopInfoRecord
    private lateinit var employee: EmployeeRecord
    private lateinit var tx: KassenbuchReadTransactionTest.RecordingTransactor
    private lateinit var service: KassenbuchServiceImpl
    private var docCounter = 0
    private var belegCounter = 0

    @BeforeEach
    fun setup() {
        db = TestDbScope.open()
        shop = db.seed.shop()
        employee = db.seed.admin()
        tx = KassenbuchReadTransactionTest.RecordingTransactor(db.engine.transactor)
        service = newService(linkRecords = KassenbuchRecordRepositoryImpl(db.engine))
    }

    /**
     * The service under test; its [KassenbuchDocumentLinks] reads and writes through [linkRecords], its own reads (the
     * confirming read of a lost race among them) through [serviceRecords].
     */
    private fun newService(
        linkRecords: KassenbuchRecordRepository,
        serviceRecords: KassenbuchRecordRepository = KassenbuchRecordRepositoryImpl(db.engine),
    ): KassenbuchServiceImpl =
        db.seed.kassenbuchServiceOf(
            terminalRepository = failing(),
            records = serviceRecords,
            documents = db.seed.kassenbuchDocuments(pdfGenerationService = failing(), documentManagementService = failing()),
            configManager = failing(),
            tx = tx,
            links =
                KassenbuchDocumentLinks(
                    linkRecords,
                    db.seed.kassenbuchDocuments(pdfGenerationService = failing(), documentManagementService = failing()),
                ),
            signer =
                db.seed.kassenbuchTseSigner(
                    failing(),
                    TseServiceFactory(
                        tseSignClient = failing(),
                        signer = db.seed.tseVorgangSigner(failing(), failing(), failing()),
                    ),
                    failing(),
                ),
        )

    @AfterEach
    fun teardown() = db.close()

    @Test
    fun `each refusal keeps its HTTP status and detail`() {
        val docA = newDocument()
        val docB = newDocument()
        val linkedA = newHeader(linked = docA)
        val linkedB = newHeader(linked = docB)
        val bare = newHeader()
        val locked = newHeader(linked = newDocument(), isLocked = true)
        val correction = newHeader(linked = newDocument(), correctionRole = CorrectionRole.REVERSAL)
        val before = linksOf(linkedA, linkedB, bare, locked, correction)

        val cases: List<Triple<String, Refusal, suspend () -> Any>> =
            listOf(
                Triple("link: unknown entry", notFound("Kassenbuch header not found: $UNKNOWN")) { link(UNKNOWN, docA) },
                Triple(
                    "link: entry already linked",
                    notFound("Kassenbuch entry $linkedA already has a linked document (id=$docA)"),
                ) { link(linkedA, docB) },
                Triple("link: unknown document", notFound("PDF document not found: $UNKNOWN")) { link(bare, UNKNOWN) },
                Triple(
                    "link: document linked elsewhere",
                    notFound("Document $docB is already linked to kassenbuch entry $linkedB"),
                ) { link(bare, docB) },
                Triple("replace: unknown entry", notFound("Kassenbuch header with id=$UNKNOWN not found")) { replace(UNKNOWN, docA) },
                Triple(
                    "replace: locked entry",
                    unprocessable("Cannot replace document on locked kassenbuch entry $locked"),
                ) { replace(locked, newDocument()) },
                Triple(
                    "replace: correction entry",
                    unprocessable("Cannot unlink or replace the document of correction entry $correction"),
                ) { replace(correction, newDocument()) },
                Triple("replace: unknown document", notFound("PDF document not found: $UNKNOWN")) { replace(linkedA, UNKNOWN) },
                Triple(
                    "replace: document linked to a different entry",
                    unprocessable("Document $docB is already linked to kassenbuch entry $linkedB"),
                ) { replace(linkedA, docB) },
                Triple("unlink: unknown entry", notFound("Kassenbuch header with id=$UNKNOWN not found")) { unlink(UNKNOWN) },
                Triple(
                    "unlink: correction entry",
                    unprocessable("Cannot unlink or replace the document of correction entry $correction"),
                ) { unlink(correction) },
            )

        cases.forEach { (name, expected, call) ->
            tx.calls.clear()
            val auditBefore = auditRows().size
            val thrown = runCatching { runBlocking { call() } }.exceptionOrNull()
            assertTrue(thrown is PosException, "$name: expected a PosException, got $thrown")
            assertEquals(expected, Refusal(thrown.httpStatus, thrown.code, thrown.message), name)
            assertOneWriteTransaction(name)
            assertEquals(before, linksOf(linkedA, linkedB, bare, locked, correction), "$name leaves every link as it was")
            assertEquals(
                listOf("${operationOf(name)}|FAILED|FAILED|ERROR: PosException: ${expected.detail}"),
                auditRows().drop(auditBefore),
                "$name writes one FAILED audit row with the refusal as its reason",
            )
        }
    }

    @Test
    fun `a link that loses the race to another entry is refused as the guard refuses it`() {
        val document = newDocument()
        val winner = newHeader(linked = document)
        val loser = newHeader()
        val racing = newService(linkRecords = StaleOnceRecords(KassenbuchRecordRepositoryImpl(db.engine)))

        tx.calls.clear()
        val thrown = runCatching { runBlocking { racing.linkDocument(employee.id.toString(), DEVICE, loser, document) } }.exceptionOrNull()

        val detail = "Document $document is already linked to kassenbuch entry $winner"
        assertTrue(thrown is PosException, "expected the guard's refusal, got $thrown")
        assertEquals(notFound(detail), Refusal(thrown.httpStatus, thrown.code, thrown.message))
        assertRaceRefused(winner, loser, document, "LINK_CASH_BOOK_DOCUMENT", detail)
    }

    @Test
    fun `a replace that loses the race to another entry is refused as the guard refuses it`() {
        val document = newDocument()
        val winner = newHeader(linked = document)
        val own = newDocument()
        val loser = newHeader(linked = own)
        val racing = newService(linkRecords = StaleOnceRecords(KassenbuchRecordRepositoryImpl(db.engine)))

        tx.calls.clear()
        val thrown =
            runCatching { runBlocking { racing.replaceDocument(employee.id.toString(), DEVICE, loser, document) } }.exceptionOrNull()

        val detail = "Document $document is already linked to kassenbuch entry $winner"
        assertTrue(thrown is PosException, "expected the guard's refusal, got $thrown")
        assertEquals(unprocessable(detail), Refusal(thrown.httpStatus, thrown.code, thrown.message))
        assertRaceRefused(winner, loser, document, "REPLACE_CASH_BOOK_DOCUMENT", detail, loserLink = own)
    }

    @Test
    fun `a unique violation the confirming read cannot explain is rethrown unchanged`() {
        val document = newDocument()
        val headerId = newHeader()
        val violation = SQLException("duplicate key value violates unique constraint", "23505")
        val racing = newService(linkRecords = FailingLinkRecords(KassenbuchRecordRepositoryImpl(db.engine), violation))

        tx.calls.clear()
        val thrown = runCatching { runBlocking { racing.linkDocument(employee.id.toString(), DEVICE, headerId, document) } }.exceptionOrNull()

        assertTrue(thrown.isOrRecovers(violation), "expected the unique violation itself, got $thrown")
        assertEquals(listOf(true, false), tx.calls.map { it.write }, "the write, then the confirming read")
        assertEquals(listOf<Long?>(null), linksOf(headerId), "nothing linked")
        assertEquals("LINK_CASH_BOOK_DOCUMENT|FAILED|FAILED|ERROR: SQLException: ${violation.message}", auditRows().last())
    }

    @Test
    fun `a confirming read that fails keeps the unique violation, with the read's failure suppressed`() {
        val document = newDocument()
        val headerId = newHeader()
        val violation = SQLException("duplicate key value violates unique constraint", "23505")
        val readFailure = IllegalStateException("confirming read failed")
        val racing =
            newService(
                linkRecords = FailingLinkRecords(KassenbuchRecordRepositoryImpl(db.engine), violation),
                serviceRecords = FailingLinkedToRecords(KassenbuchRecordRepositoryImpl(db.engine), readFailure),
            )

        val thrown = runCatching { runBlocking { racing.linkDocument(employee.id.toString(), DEVICE, headerId, document) } }.exceptionOrNull()

        assertTrue(thrown.isOrRecovers(violation), "expected the unique violation, not the read's failure: $thrown")
        val chain = generateSequence(thrown) { it.cause }.toList()
        assertTrue(chain.any { e -> e.suppressed.any { it === readFailure || it.cause === readFailure } }, "the read's failure is suppressed on it")
        assertEquals("LINK_CASH_BOOK_DOCUMENT|FAILED|FAILED|ERROR: SQLException: ${violation.message}", auditRows().last())
    }

    @Test
    fun `the response shows the document just linked, replaced or cleared`() {
        val first = newDocument()
        val second = newDocument()
        val headerId = newHeader()

        tx.calls.clear()
        val linked = runBlocking { link(headerId, first) }
        assertOneWriteTransaction("link")
        assertShows(first, linked, "link")
        assertEquals(first, linksOf(headerId).single())

        tx.calls.clear()
        val replaced = runBlocking { replace(headerId, second) }
        assertOneWriteTransaction("replace")
        assertShows(second, replaced, "replace")
        assertEquals(second, linksOf(headerId).single())

        // Replacing with the document the entry already holds is allowed: the guard refuses only another entry's.
        val same = runBlocking { replace(headerId, second) }
        assertShows(second, same, "replace with the same document")

        tx.calls.clear()
        val cleared = runBlocking { unlink(headerId) }
        assertOneWriteTransaction("unlink")
        assertNull(cleared.linkedDocument, "unlink returns the cleared link")
        assertFalse(cleared.hasLinkedDocuments)
        assertEquals(0, cleared.linkedDocumentCount)
        assertNull(linksOf(headerId).single())

        // Unlinking an entry that holds no link succeeds and returns it unlinked, as on the start code.
        tx.calls.clear()
        val bare = runBlocking { unlink(newHeader()) }
        assertOneWriteTransaction("unlink without a link")
        assertNull(bare.linkedDocument, "unlink without a link")
        assertEquals(0, bare.linkedDocumentCount)

        // The replaced and the cleared document rows stay: neither path deletes or deactivates a document.
        run {
            assertTrue(ClosingDocuments(db.seed).find(first)!!.isActive, "the replaced document row is kept, active")
            assertTrue(ClosingDocuments(db.seed).find(second)!!.isActive, "the unlinked document row is kept, active")
        }
    }

    @Test
    fun `a locked entry's document cannot be replaced, a correction's cannot be unlinked or replaced`() {
        val lockedDoc = newDocument()
        val locked = newHeader(linked = lockedDoc, isLocked = true)
        val correctionDoc = newDocument()
        val correction = newHeader(linked = correctionDoc, correctionRole = CorrectionRole.RE_ENTRY)

        val replaceLocked = runCatching { runBlocking { replace(locked, newDocument()) } }.exceptionOrNull()
        assertEquals(PosErrorCode.VALIDATION_FAILED, (replaceLocked as PosException).code)
        val replaceCorrection = runCatching { runBlocking { replace(correction, newDocument()) } }.exceptionOrNull()
        assertEquals(PosErrorCode.VALIDATION_FAILED, (replaceCorrection as PosException).code)
        val unlinkCorrection = runCatching { runBlocking { unlink(correction) } }.exceptionOrNull()
        assertEquals(PosErrorCode.VALIDATION_FAILED, (unlinkCorrection as PosException).code)
        assertEquals(listOf(lockedDoc, correctionDoc), linksOf(locked, correction))

        // As on the start code: the lock guards only replace. A locked entry can still be unlinked, then linked again.
        assertNull(runBlocking { unlink(locked) }.linkedDocument)
        assertShows(lockedDoc, runBlocking { link(locked, lockedDoc) }, "link on a locked entry")
    }

    // ── rig ──────────────────────────────────────────────────────────────────────────────────────

    /**
     * [inner], except that its first [headerLinkedTo] answers null: the guard of a request that read before a racing
     * link committed. The write then meets the unique index on `linked_document_id`, as the loser of the race does.
     */
    private class StaleOnceRecords(
        private val inner: KassenbuchRecordRepository,
    ) : KassenbuchRecordRepository by inner {
        var staleReads = 0

        override fun headerLinkedTo(documentId: Long): Long? {
            if (staleReads == 0) {
                staleReads++
                return null
            }
            return inner.headerLinkedTo(documentId)
        }
    }

    /** [inner], except that [setLinkedDocument] throws [violation], as a write the unique index refuses does. */
    private class FailingLinkRecords(
        private val inner: KassenbuchRecordRepository,
        private val violation: SQLException,
    ) : KassenbuchRecordRepository by inner {
        override fun setLinkedDocument(
            headerId: Long,
            documentId: Long,
        ): Boolean = throw violation
    }

    /** [inner], except that [headerLinkedTo] throws [failure]: the service's confirming read failing. */
    private class FailingLinkedToRecords(
        private val inner: KassenbuchRecordRepository,
        private val failure: RuntimeException,
    ) : KassenbuchRecordRepository by inner {
        override fun headerLinkedTo(documentId: Long): Long? = throw failure
    }

    /** This exception is [original], or the stack-trace-recovered copy coroutines make of it (whose cause it is). */
    private fun Throwable?.isOrRecovers(original: Throwable): Boolean = this === original || (this != null && cause === original)

    /**
     * After a lost race: one write transaction (rolled back), then one read transaction confirming the other entry's
     * link, no transaction left open; the winner keeps the document, the loser keeps [loserLink]; one FAILED audit row
     * whose reason is the guard's refusal, as the start code wrote it.
     */
    private fun assertRaceRefused(
        winner: Long,
        loser: Long,
        document: Long,
        operation: String,
        detail: String,
        loserLink: Long? = null,
    ) {
        assertEquals(listOf(true, false), tx.calls.map { it.write }, "the write, then the confirming read")
        assertTrue(tx.calls.all { it.outer == null }, "neither runs inside another transaction")
        assertNull(db.engine.driver.currentTransaction(), "no transaction left open")
        assertEquals(listOf(document, loserLink), linksOf(winner, loser), "only the winner holds the document")
        assertEquals("$operation|FAILED|FAILED|ERROR: PosException: $detail", auditRows().last())
    }

    /** `<operation>|SUCCESS|<entity_id>`, or `<operation>|FAILED|<entity_id>|<reason>`, in id order. */
    private fun auditRows(): List<String> =
        TableDump(db.sql)
            .dump("transaction_audit_log", listOf("operation", "reason", "entity_id"), "id")
            .lines()
            .drop(1)
            .filter { it.isNotEmpty() }
            .map { line ->
                val (operation, reason, entityId) = line.split("|", limit = 3)
                if (reason == "Success") "$operation|SUCCESS|$entityId" else "$operation|FAILED|$entityId|$reason"
            }

    private fun operationOf(caseName: String): String =
        when (caseName.substringBefore(":")) {
            "link" -> "LINK_CASH_BOOK_DOCUMENT"
            "replace" -> "REPLACE_CASH_BOOK_DOCUMENT"
            else -> "UNLINK_CASH_BOOK_DOCUMENT"
        }

    private data class Refusal(
        val status: HttpStatusCode,
        val code: PosErrorCode,
        val detail: String?,
    )

    private fun notFound(detail: String) = Refusal(HttpStatusCode.NotFound, PosErrorCode.RESOURCE_NOT_FOUND, detail)

    private fun unprocessable(detail: String) = Refusal(HttpStatusCode.UnprocessableEntity, PosErrorCode.VALIDATION_FAILED, detail)

    private suspend fun link(
        headerId: Long,
        documentId: Long,
    ) = service.linkDocument(employee.id.toString(), DEVICE, headerId, documentId)

    private suspend fun replace(
        headerId: Long,
        documentId: Long,
    ) = service.replaceDocument(employee.id.toString(), DEVICE, headerId, documentId)

    private suspend fun unlink(headerId: Long) = service.unlinkDocument(employee.id.toString(), DEVICE, headerId)

    private fun assertOneWriteTransaction(name: String) {
        assertEquals(1, tx.calls.size, "$name runs one transaction")
        assertTrue(tx.calls.single().write, "$name runs in a write transaction")
        assertNull(tx.calls.single().outer, "$name opens no transaction around tx.run")
        assertNull(db.engine.driver.currentTransaction(), "$name leaves no transaction open")
    }

    private fun assertShows(
        documentId: Long,
        detail: KassenbuchDto.KassenbuchGroupedDetailDto,
        name: String,
    ) {
        assertEquals(documentId, detail.linkedDocument?.id, "$name returns the document it wrote")
        assertTrue(detail.hasLinkedDocuments, name)
        assertEquals(1, detail.linkedDocumentCount, name)
    }

    private fun linksOf(vararg headerIds: Long): List<Long?> = run { headerIds.map { db.seed.header(it).linkedDocumentId } }

    private fun newHeader(
        linked: Long? = null,
        isLocked: Boolean = false,
        correctionRole: CorrectionRole? = null,
    ): Long =
        run {
            db.fiscalRows.kassenbuchHeader(
                shopId = shop.shopId,
                cashBookId = db.seed.fiscalBook(shop.shopId).id,
                employeeId = employee.id,
                entryType = KassenbuchEntryType.CASH_DEPOSIT,
                belegNr = "2026-04-%04d".format(++belegCounter),
                belegDatum = "13.04.2026",
                belegtext = "Einlage",
                waehrung = "EUR",
                totalAmount = BigDecimal("10.0000"),
                currentBalance = BigDecimal("10.0000"),
                tseSigningStatus = TseSigningStatus.SIGNED,
                linkedDocumentId = linked,
                isLocked = isLocked,
                correctionRole = correctionRole,
                createdAt = currentTimeStamp(),
            )
        }

    private fun newDocument(): Long {
        val filename = "link-${++docCounter}.pdf"
        return run {
            ClosingDocuments(db.seed)
                .create(
                    filename = filename,
                    fileType = "INVOICE",
                    filePath = "/tmp/test/$filename",
                    fileSize = 1024L,
                    uploadedAt = currentTimeStamp(),
                    uploadedBy = employee.id,
                    contentHash = "hash-$filename",
                    mediaType = "application/pdf",
                ).id
        }
    }

    private inline fun <reified T : Any> failing(): T =
        Proxy.newProxyInstance(T::class.java.classLoader, arrayOf(T::class.java)) { _, method, _ ->
            when (method.name) {
                "toString" -> "Failing${T::class.simpleName}"
                "hashCode" -> 0
                "equals" -> false
                // The detail DTO carries the shop currency.
                "getDefaultCurrency" -> "EUR"
                else -> throw NotImplementedError("${T::class.simpleName}.${method.name} must not be called by a document-link write")
            }
        } as T

    private companion object {
        const val DEVICE = "test-device"
        const val UNKNOWN = 999_999L
    }
}
