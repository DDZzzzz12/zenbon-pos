package org.example.project.features.document

import kotlinx.coroutines.runBlocking
import kotlinx.datetime.LocalDateTime
import org.example.project.core.domain.enums.document.ProcessingStatus
import org.example.project.db.DatabaseEngine
import org.example.project.features.document.data.repository.DocumentRecordRepositoryImpl
import org.example.project.features.document.domain.repository.DocumentRecordRepository
import org.example.project.features.document.domain.repository.DocumentSearchFilter
import org.example.project.features.document.domain.repository.UnlinkedDocumentFilter
import org.example.project.features.supplier.AccountingTestRows
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import java.math.BigDecimal
import java.util.UUID
import kotlin.test.assertEquals

/**
 * The document search ([DocumentRecordRepository.search], [DocumentRecordRepository.count]) and the
 * unlinked candidates on every engine. Subclasses supply a fresh, empty database with the accounting schema
 * per test through [newEngine]. Rows are written by [AccountingTestRows], so SQLite timestamps are the
 * adapter's fixed-width text the date bounds compare against.
 *
 * Case-insensitivity is asserted for ASCII only: SQLite's `lower()` folds ASCII letters and leaves `Ä`
 * as it is, where Postgres folds it. That gap is recorded in `DocumentSearch.sq`, not pinned here.
 */
abstract class DocumentSearchContract {
    abstract fun newEngine(): DatabaseEngine

    /** Cleanup that must run once the engine is closed (deleting a database file). */
    protected open fun afterEngineClosed() = Unit

    protected lateinit var engine: DatabaseEngine
    private lateinit var repository: DocumentRecordRepository

    @BeforeEach
    fun setUpContract() {
        engine = newEngine()
        repository = DocumentRecordRepositoryImpl(engine) { LocalDateTime.parse("2026-07-01T08:00:00") }
    }

    @AfterEach
    fun closeEngine() {
        engine.close()
        afterEngineClosed()
    }

    private fun <T> write(block: () -> T): T = runBlocking { engine.transactor.run(write = true, block = block) }

    private fun <T> read(block: () -> T): T = runBlocking { engine.transactor.run(block = block) }

    private fun at(text: String) = LocalDateTime.parse(text)

    private fun uploader(): UUID = UUID.randomUUID().also { write { AccountingTestRows.employee(engine, it) } }

    @Suppress("LongParameterList")
    private fun document(
        uploadedAt: String = "2026-03-01T10:00:00",
        fileType: String = "INVOICE",
        isActive: Boolean = true,
        filename: String = "beleg.pdf",
        ocrText: String? = null,
        uploadedBy: UUID? = null,
    ): Long =
        write {
            AccountingTestRows.document(
                engine,
                filename = filename,
                uploadedAt = at(uploadedAt),
                fileType = fileType,
                isActive = isActive,
                uploadedBy = uploadedBy,
                ocrText = ocrText,
            )
        }

    private fun invoiceOf(
        documentId: Long,
        seller: String? = null,
        number: String? = null,
        issueDate: String? = null,
        gross: String? = null,
    ) = write { AccountingTestRows.documentInvoice(engine, documentId, seller, number, issueDate?.let(::at), gross) }

    private fun legacyInvoiceOf(
        documentId: Long,
        invoiceDate: String? = null,
        vendor: String? = null,
    ) = write { AccountingTestRows.legacyInvoiceMetadata(engine, documentId, invoiceDate?.let(::at), gross = null, vendor = vendor) }

    private fun statementOf(
        documentId: Long,
        statementDate: String,
    ) = write { AccountingTestRows.bankStatement(engine, documentId, at(statementDate)) }

    private fun legacyBankOf(
        documentId: Long,
        bankName: String? = null,
        statementNumber: String? = null,
        statementDate: String? = null,
        closingBalance: String? = null,
    ) = write { AccountingTestRows.legacyBankMetadata(engine, documentId, bankName, statementNumber, statementDate?.let(::at), closingBalance) }

    /** The ids [search] returns unpaged, in its order; also checks that [count] agrees. */
    private fun ids(filter: DocumentSearchFilter = DocumentSearchFilter()): List<Long> {
        val found = read { repository.search(filter, offset = 0, limit = Int.MAX_VALUE) }.map { it.id }
        assertEquals(found.size.toLong(), read { repository.count(filter) }, "count must agree with the unpaged search for $filter")
        return found
    }

    private fun idSet(filter: DocumentSearchFilter) = ids(filter).toSet()

    @Test
    fun `no filter returns active documents newest first with an id tie-break`() {
        val oldest = document(uploadedAt = "2026-03-01T10:00:00")
        val tiedFirst = document(uploadedAt = "2026-03-02T10:00:00")
        val tiedSecond = document(uploadedAt = "2026-03-02T10:00:00")
        document(uploadedAt = "2026-03-03T10:00:00", isActive = false)

        assertEquals(listOf(tiedSecond, tiedFirst, oldest), ids())
    }

    @Test
    fun `activeOnly false includes soft-deleted documents`() {
        val active = document(uploadedAt = "2026-03-01T10:00:00")
        val deleted = document(uploadedAt = "2026-03-02T10:00:00", isActive = false)

        assertEquals(listOf(deleted, active), ids(DocumentSearchFilter(activeOnly = false)))
        assertEquals(listOf(active), ids(DocumentSearchFilter(activeOnly = true)))
    }

    @Test
    fun `fileType and processing statuses filter, null and empty statuses mean every status`() {
        val invoiceNone = document(fileType = "INVOICE")
        val invoiceCompleted = document(fileType = "INVOICE")
        val statementReviewed = document(fileType = "BANK_STATEMENT")
        write {
            repository.updateProcessingStatus(invoiceCompleted, ProcessingStatus.COMPLETED)
            repository.updateProcessingStatus(statementReviewed, ProcessingStatus.REVIEWED)
        }
        val all = setOf(invoiceNone, invoiceCompleted, statementReviewed)

        assertEquals(setOf(invoiceNone, invoiceCompleted), idSet(DocumentSearchFilter(fileType = "INVOICE")))
        assertEquals(emptySet(), idSet(DocumentSearchFilter(fileType = "")), "a blank fileType is a filter, not off")
        assertEquals(setOf(invoiceNone), idSet(DocumentSearchFilter(processingStatuses = listOf(ProcessingStatus.NONE))))
        assertEquals(
            setOf(invoiceCompleted, statementReviewed),
            idSet(DocumentSearchFilter(processingStatuses = listOf(ProcessingStatus.COMPLETED, ProcessingStatus.REVIEWED))),
        )
        assertEquals(
            setOf(invoiceCompleted),
            idSet(DocumentSearchFilter(fileType = "INVOICE", processingStatuses = listOf(ProcessingStatus.COMPLETED, ProcessingStatus.REVIEWED))),
        )
        assertEquals(all, idSet(DocumentSearchFilter(processingStatuses = null)))
        assertEquals(all, idSet(DocumentSearchFilter(processingStatuses = emptyList())))
    }

    @Test
    fun `the document date prefers the invoice, then legacy invoice, then statement, then legacy statement, then the upload date`() {
        val upload = "2026-06-15T09:00:00"
        val byInvoice = document(uploadedAt = upload)
        invoiceOf(byInvoice, issueDate = "2026-01-10T00:00:00")
        legacyInvoiceOf(byInvoice, invoiceDate = "2026-02-11T00:00:00")
        statementOf(byInvoice, "2026-03-12T00:00:00")
        legacyBankOf(byInvoice, statementDate = "2026-04-13T00:00:00")

        val byLegacyInvoice = document(uploadedAt = upload)
        legacyInvoiceOf(byLegacyInvoice, invoiceDate = "2026-02-10T00:00:00")
        statementOf(byLegacyInvoice, "2026-03-12T00:00:00")
        legacyBankOf(byLegacyInvoice, statementDate = "2026-04-13T00:00:00")

        val byStatement = document(uploadedAt = upload, fileType = "BANK_STATEMENT")
        statementOf(byStatement, "2026-03-10T00:00:00")
        legacyBankOf(byStatement, statementDate = "2026-04-13T00:00:00")

        val byLegacyStatement = document(uploadedAt = upload, fileType = "BANK_STATEMENT")
        legacyBankOf(byLegacyStatement, statementDate = "2026-04-10T00:00:00")

        val byUpload = document(uploadedAt = "2026-05-10T09:00:00")

        assertEquals(listOf(byInvoice), ids(DocumentSearchFilter(month = "2026-01")))
        assertEquals(listOf(byLegacyInvoice), ids(DocumentSearchFilter(month = "2026-02")))
        assertEquals(listOf(byStatement), ids(DocumentSearchFilter(month = "2026-03")))
        assertEquals(listOf(byLegacyStatement), ids(DocumentSearchFilter(month = "2026-04")))
        assertEquals(listOf(byUpload), ids(DocumentSearchFilter(month = "2026-05")))
        assertEquals(emptyList(), ids(DocumentSearchFilter(month = "2026-06")), "no document is filed under its upload date when it has one of its own")
    }

    @Test
    fun `an invoice without a date falls through to the next leg`() {
        val document = document(uploadedAt = "2026-06-15T09:00:00")
        invoiceOf(document, issueDate = null)
        legacyInvoiceOf(document, invoiceDate = "2026-02-10T00:00:00")

        assertEquals(listOf(document), ids(DocumentSearchFilter(month = "2026-02")))
    }

    @Test
    fun `fromDate and toDate are inclusive, the month end is exclusive, and month with fromDate takes the later start`() {
        val monthStart = document(uploadedAt = "2026-03-01T00:00:00")
        val mid = document(uploadedAt = "2026-03-15T12:00:00")
        val monthLast = document(uploadedAt = "2026-03-31T23:59:59.999999")
        val nextMonth = document(uploadedAt = "2026-04-01T00:00:00")
        val december = document(uploadedAt = "2026-12-31T23:00:00")
        val nextYear = document(uploadedAt = "2027-01-01T00:00:00")

        assertEquals(
            setOf(mid, monthLast),
            idSet(DocumentSearchFilter(fromDate = at("2026-03-15T12:00:00"), toDate = at("2026-03-31T23:59:59.999999"))),
        )
        assertEquals(setOf(monthStart, mid), idSet(DocumentSearchFilter(toDate = at("2026-03-15T12:00:00"))))
        assertEquals(setOf(monthStart, mid, monthLast), idSet(DocumentSearchFilter(month = "2026-03")))
        assertEquals(setOf(mid, monthLast), idSet(DocumentSearchFilter(month = "2026-03", fromDate = at("2026-03-15T12:00:00"))))
        assertEquals(
            setOf(monthStart, mid, monthLast),
            idSet(DocumentSearchFilter(month = "2026-03", fromDate = at("2026-02-01T00:00:00"))),
            "the month's start is later than fromDate, so it bounds",
        )
        assertEquals(setOf(monthStart, mid), idSet(DocumentSearchFilter(month = "2026-03", toDate = at("2026-03-15T12:00:00"))))
        assertEquals(setOf(december), idSet(DocumentSearchFilter(month = "2026-12")), "December ends at the next year's first day")
        val all = setOf(monthStart, mid, monthLast, nextMonth, december, nextYear)
        assertEquals(all, idSet(DocumentSearchFilter(month = "März 2026")), "an unparsable month is ignored")
        assertEquals(all, idSet(DocumentSearchFilter(month = "2026-xx")))
    }

    @Test
    fun `uploadedBy matches the uploader only`() {
        val alice = uploader()
        val bob = uploader()
        val byAlice = document(uploadedBy = alice)
        val byBob = document(uploadedBy = bob)

        assertEquals(listOf(byAlice), ids(DocumentSearchFilter(uploadedBy = alice)))
        assertEquals(listOf(byBob), ids(DocumentSearchFilter(uploadedBy = bob)))
        assertEquals(emptyList(), ids(DocumentSearchFilter(uploadedBy = UUID.randomUUID())))
    }

    @Test
    fun `searchTerm reaches filename, OCR text, an invoice seller and the legacy bank name, ignoring ASCII case`() {
        val byFilename = document(filename = "Rechnung-ABC.pdf")
        val byOcr = document(ocrText = "Ihre Rechnung von Telekom")
        val bySeller = document()
        invoiceOf(bySeller, seller = "Stadtwerke Bonn")
        val byBank = document(fileType = "BANK_STATEMENT")
        legacyBankOf(byBank, bankName = "Sparkasse KölnBonn")
        val byLegacyVendorOnly = document()
        legacyInvoiceOf(byLegacyVendorOnly, vendor = "Stadtwerke Bonn")
        val unrelated = document(filename = "scan.pdf")

        assertEquals(listOf(byFilename), ids(DocumentSearchFilter(searchTerm = "abc")))
        assertEquals(listOf(byOcr), ids(DocumentSearchFilter(searchTerm = "TELEKOM")))
        assertEquals(listOf(bySeller), ids(DocumentSearchFilter(searchTerm = "stadtWERKE")), "the legacy vendor is not searched")
        assertEquals(listOf(byBank), ids(DocumentSearchFilter(searchTerm = "sparKASSE")))
        assertEquals(
            setOf(byFilename, byOcr, bySeller, byBank, byLegacyVendorOnly, unrelated),
            idSet(DocumentSearchFilter(searchTerm = "   ")),
            "a blank term is off",
        )
    }

    @Test
    fun `vendorName and invoiceNumber match through any invoice of the document without duplicating it`() {
        val twoInvoices = document()
        invoiceOf(twoInvoices, seller = "Alpha GmbH", number = "RE-1")
        invoiceOf(twoInvoices, seller = "Beta AG", number = "RE-2")
        val other = document()
        invoiceOf(other, seller = "Gamma KG", number = "RE-3")

        assertEquals(listOf(twoInvoices), ids(DocumentSearchFilter(vendorName = "alpha")))
        assertEquals(listOf(twoInvoices), ids(DocumentSearchFilter(vendorName = "BETA")))
        assertEquals(listOf(twoInvoices), ids(DocumentSearchFilter(invoiceNumber = "RE-2")))
        assertEquals(emptyList(), ids(DocumentSearchFilter(invoiceNumber = "re-2")), "the number is an exact match")
        assertEquals(
            listOf(twoInvoices),
            ids(DocumentSearchFilter(vendorName = "alpha", invoiceNumber = "RE-2")),
            "each filter may match a different invoice of the document",
        )
        assertEquals(setOf(twoInvoices, other), idSet(DocumentSearchFilter(searchTerm = "a")), "two matching invoices still give one row")
        assertEquals(setOf(twoInvoices, other), idSet(DocumentSearchFilter(vendorName = " ", invoiceNumber = "")))
    }

    @Test
    fun `amount bounds are inclusive on the invoice gross and the legacy closing balance`() {
        val invoiceGross = document()
        invoiceOf(invoiceGross, gross = "100.10")
        val legacyBalance = document(fileType = "BANK_STATEMENT")
        legacyBankOf(legacyBalance, closingBalance = "100.10")
        val small = document()
        invoiceOf(small, gross = "9.00")
        val noAmount = document()

        assertEquals(setOf(invoiceGross, legacyBalance), idSet(DocumentSearchFilter(minAmount = BigDecimal("100.10"))))
        assertEquals(setOf(invoiceGross, legacyBalance, small), idSet(DocumentSearchFilter(maxAmount = BigDecimal("100.10"))))
        assertEquals(emptySet(), idSet(DocumentSearchFilter(minAmount = BigDecimal("100.11"))))
        assertEquals(setOf(small), idSet(DocumentSearchFilter(maxAmount = BigDecimal("100.09"))))
        assertEquals(
            setOf(invoiceGross, legacyBalance),
            idSet(DocumentSearchFilter(minAmount = BigDecimal("10"))),
            "numeric, not text: 9.00 is below 10",
        )
        assertEquals(setOf(small), idSet(DocumentSearchFilter(minAmount = BigDecimal("9.00"), maxAmount = BigDecimal("9.00"))))
        assertEquals(setOf(invoiceGross, legacyBalance, small, noAmount), idSet(DocumentSearchFilter()))
    }

    @Test
    fun `a document without bank metadata is untouched by filters that do not mention bank columns`() {
        val alice = uploader()
        val plain = document(filename = "plain-scan.pdf", uploadedBy = alice)
        val withBank = document(filename = "plain-auszug.pdf", fileType = "INVOICE", uploadedBy = alice)
        legacyBankOf(withBank, bankName = "Volksbank", closingBalance = "5.00")

        assertEquals(setOf(plain, withBank), idSet(DocumentSearchFilter()))
        assertEquals(setOf(plain, withBank), idSet(DocumentSearchFilter(fileType = "INVOICE", uploadedBy = alice)))
        assertEquals(setOf(plain, withBank), idSet(DocumentSearchFilter(searchTerm = "plain")))
        assertEquals(setOf(plain, withBank), idSet(DocumentSearchFilter(processingStatuses = listOf(ProcessingStatus.NONE))))
        assertEquals(setOf(withBank), idSet(DocumentSearchFilter(bankName = "volks")))
    }

    @Test
    fun `bankName and statementNumber match the legacy bank row`() {
        val sparkasse = document(fileType = "BANK_STATEMENT")
        legacyBankOf(sparkasse, bankName = "Sparkasse KölnBonn", statementNumber = "AZ-7")
        val volksbank = document(fileType = "BANK_STATEMENT")
        legacyBankOf(volksbank, bankName = "Volksbank", statementNumber = "AZ-8")
        val normalizedOnly = document(fileType = "BANK_STATEMENT")
        statementOf(normalizedOnly, "2026-03-01T00:00:00")

        assertEquals(listOf(sparkasse), ids(DocumentSearchFilter(bankName = "SPARKASSE")))
        assertEquals(listOf(volksbank), ids(DocumentSearchFilter(statementNumber = "AZ-8")))
        assertEquals(emptyList(), ids(DocumentSearchFilter(statementNumber = "az-8")), "the statement number is an exact match")
        assertEquals(listOf(sparkasse), ids(DocumentSearchFilter(bankName = "kasse", statementNumber = "AZ-7")))
        assertEquals(emptyList(), ids(DocumentSearchFilter(bankName = "kasse", statementNumber = "AZ-8")))
        assertEquals(setOf(sparkasse, volksbank, normalizedOnly), idSet(DocumentSearchFilter(bankName = "", statementNumber = " ")))
    }

    @Test
    fun `count agrees with an unpaged search for every filter above`() {
        val alice = uploader()
        val a = document(uploadedAt = "2026-03-05T10:00:00", filename = "Alpha.pdf", uploadedBy = alice, ocrText = "telekom")
        invoiceOf(a, seller = "Alpha", number = "RE-1", issueDate = "2026-02-01T00:00:00", gross = "50.00")
        invoiceOf(a, seller = "Beta", number = "RE-2", gross = "150.00")
        val b = document(uploadedAt = "2026-03-06T10:00:00", fileType = "BANK_STATEMENT")
        legacyBankOf(b, bankName = "Sparkasse", statementNumber = "1", statementDate = "2026-03-01T00:00:00", closingBalance = "75.00")
        document(uploadedAt = "2026-03-07T10:00:00", isActive = false)
        val c = document(uploadedAt = "2026-04-01T10:00:00")
        write { repository.updateProcessingStatus(c, ProcessingStatus.FAILED) }

        val filters =
            listOf(
                DocumentSearchFilter(),
                DocumentSearchFilter(activeOnly = false),
                DocumentSearchFilter(fileType = "INVOICE"),
                DocumentSearchFilter(processingStatuses = listOf(ProcessingStatus.FAILED, ProcessingStatus.NONE)),
                DocumentSearchFilter(month = "2026-03"),
                DocumentSearchFilter(fromDate = at("2026-02-01T00:00:00"), toDate = at("2026-03-31T00:00:00")),
                DocumentSearchFilter(uploadedBy = alice),
                DocumentSearchFilter(searchTerm = "a"),
                DocumentSearchFilter(vendorName = "a"),
                DocumentSearchFilter(invoiceNumber = "RE-2"),
                DocumentSearchFilter(minAmount = BigDecimal("60")),
                DocumentSearchFilter(maxAmount = BigDecimal("80")),
                DocumentSearchFilter(minAmount = BigDecimal("60"), maxAmount = BigDecimal("80")),
                DocumentSearchFilter(bankName = "spark"),
                DocumentSearchFilter(statementNumber = "1"),
                DocumentSearchFilter(searchTerm = "a", minAmount = BigDecimal("1"), month = "2026-03", activeOnly = false),
            )
        val totals = filters.map { ids(it).size }

        assertEquals(listOf(3, 4, 2, 3, 1, 2, 1, 2, 1, 1, 2, 2, 2, 1, 1, 1), totals)
    }

    @Test
    fun `paging walks the order once`() {
        val created = (1..5).map { document(uploadedAt = "2026-03-0${6 - it % 3}T10:00:00") }
        val full = ids()

        val pages = (0 until 3).flatMap { page -> read { repository.search(DocumentSearchFilter(), offset = page * 2, limit = 2) }.map { it.id } }

        assertEquals(full, pages)
        assertEquals(created.toSet(), pages.toSet())
        assertEquals(5, pages.distinct().size)
        assertEquals(1, read { repository.search(DocumentSearchFilter(), offset = 4, limit = 2) }.size)
    }

    @Test
    @Suppress("ktlint:standard:max-line-length") // the contract's test name, verbatim
    fun `unlinked candidates leave out documents linked on either side, keep them for bank statements, and apply excludeTypes, the name search and the upload bounds`() {
        val plain = document(uploadedAt = "2026-03-05T10:00:00", filename = "Rechnung.pdf")
        val linkedDocument = document(uploadedAt = "2026-03-06T10:00:00")
        val statement = document(uploadedAt = "2026-03-07T10:00:00", fileType = "BANK_STATEMENT", filename = "Kontoauszug-Mai.pdf")
        write { AccountingTestRows.link(engine, linkedDocument, statement) }
        val unlinkedStatement = document(uploadedAt = "2026-03-07T10:00:00", fileType = "BANK_STATEMENT", filename = "Kontoauszug-Juni.pdf")
        val zBon = document(uploadedAt = "2026-03-08T10:00:00", fileType = "ZBON_REPORT")
        val tiedLater = document(uploadedAt = "2026-03-20T10:00:00", filename = "spaet.pdf")
        val tiedLatest = document(uploadedAt = "2026-03-20T10:00:00", filename = "spaet-2.pdf")
        document(uploadedAt = "2026-03-09T10:00:00", isActive = false)

        fun candidates(filter: UnlinkedDocumentFilter) = read { repository.unlinkedCandidates(filter) }

        assertEquals(
            listOf(tiedLatest, tiedLater, zBon, unlinkedStatement, plain),
            candidates(UnlinkedDocumentFilter()).map { it.id },
            "linked on either side and inactive are out; uploaded_at DESC, id DESC",
        )
        assertEquals(at("2026-03-20T10:00:00"), candidates(UnlinkedDocumentFilter()).first().uploadedAt)
        assertEquals(
            listOf(unlinkedStatement, statement),
            candidates(UnlinkedDocumentFilter(fileType = "BANK_STATEMENT", skipLinkFilter = true)).map { it.id },
            "a bank statement stays a candidate however often it is linked",
        )
        assertEquals(
            listOf(unlinkedStatement),
            candidates(UnlinkedDocumentFilter(fileType = "BANK_STATEMENT")).map { it.id },
        )
        assertEquals(
            listOf(tiedLatest, tiedLater, unlinkedStatement, plain),
            candidates(UnlinkedDocumentFilter(excludeTypes = listOf("ZBON_REPORT", "EIGENBELEG"))).map { it.id },
        )
        assertEquals(listOf(unlinkedStatement), candidates(UnlinkedDocumentFilter(search = "KONTO")).map { it.id })
        assertEquals(
            listOf(tiedLatest, tiedLater, zBon, unlinkedStatement, plain),
            candidates(UnlinkedDocumentFilter(search = " ")).map { it.id },
            "a blank name search is off",
        )
        assertEquals(
            listOf(zBon, unlinkedStatement, plain),
            candidates(UnlinkedDocumentFilter(from = at("2026-03-05T10:00:00"), to = at("2026-03-08T10:00:00"))).map { it.id },
            "both upload bounds are inclusive",
        )
    }
}
