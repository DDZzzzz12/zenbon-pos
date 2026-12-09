package org.example.project.features.document

import kotlinx.datetime.LocalDateTime
import org.example.project.core.domain.enums.document.ProcessingStatus
import org.example.project.core.domain.enums.employee.EmployeeRole
import org.example.project.features.document.domain.repository.DocumentRecordRepository
import org.example.project.features.document.domain.repository.DocumentSearchFilter
import org.example.project.features.document.domain.repository.UnlinkedDocumentFilter
import org.example.project.testutils.seed.TestDbScope
import org.example.project.testutils.seed.TestSeed
import org.example.project.testutils.seed.documents.bankStatement
import org.example.project.testutils.seed.documents.bankStatementMetadata
import org.example.project.testutils.seed.documents.createDocument
import org.example.project.testutils.seed.documents.createLink
import org.example.project.testutils.seed.documents.invoice
import org.example.project.testutils.seed.documents.legacyInvoiceMetadata
import org.example.project.testutils.seed.documents.softDelete
import org.example.project.testutils.seed.documents.updateProcessingStatus
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import java.math.BigDecimal
import java.util.UUID
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * The fixed shared search (`DocumentRecordRepository.search`/`count`, `DocumentSearch.sq`) against the answers the
 * frozen Exposed `buildSearchQuery` gave on H2 for this matrix.
 *
 * One fixture matrix is seeded once: every leg of the document date, two invoices on one document, the
 * frozen legacy rows, both bank legs, NULL amounts and dates, an inactive row, an equal upload timestamp and
 * a link. Every filter of the contract runs alone and in every pair. The Exposed side's answers were recorded from
 * an H2 run of the old test on 2026-11-22 (step 5 S4p) into `document-search-parity.expected.tsv`: one line per case,
 * `name TAB file names of the matching documents (sorted) TAB total` (the unlinked-list cases carry `-` as total).
 * Documents are named by their file name, not their id, so the record holds the structure, not a generated id. Order
 * is not compared: the new search adds an `id DESC` tie-break.
 *
 * This class also replaces the former `DocumentSearchPostgresParityTest`, which ran the same matrix on an embedded
 * PostgreSQL with Flyway: TestDb is that engine, so a second run of the same matrix is this one.
 */
@Tag("testdb")
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
@DisplayName("Document search — shared query matches the recorded Exposed answers")
class DocumentSearchParityTest {
    private lateinit var db: TestDbScope
    private lateinit var admin: UUID
    private lateinit var manager: UUID
    private val seed: TestSeed get() = db.seed
    private val names = mutableMapOf<Long, String>()

    /** Case name to (file names, total), from the recorded H2 run. */
    private val recorded: Map<String, Pair<Set<String>, String>> by lazy {
        val text =
            checkNotNull(javaClass.getResourceAsStream("/document-search-parity.expected.tsv")) { "recording missing" }
                .bufferedReader()
                .readText()
        text.lines().filter { it.isNotBlank() }.associate { line ->
            val (name, files, total) = line.split("\t")
            name to (files.split(",").filter { it.isNotEmpty() }.toSet() to total)
        }
    }

    @BeforeAll
    fun setUpMatrix() {
        db = TestDbScope.open()
        seed()
    }

    @AfterAll
    fun tearDownMatrix() = db.close()

    private fun at(text: String) = LocalDateTime.parse(text)

    private fun document(
        filename: String,
        fileType: String,
        uploadedAt: String,
        uploadedBy: UUID,
        ocrText: String? = null,
    ): Long =
        seed
            .createDocument(
                filename = filename,
                fileType = fileType,
                filePath = "/nonexistent/${UUID.randomUUID()}/$filename",
                fileSize = 1024L,
                uploadedAt = at(uploadedAt),
                uploadedBy = uploadedBy,
                contentHash = "hash-${UUID.randomUUID()}",
                ocrText = ocrText,
            ).id
            .also { names[it] = filename }

    @Suppress("LongMethod")
    private fun seed() {
        seed.shop()
        admin = seed.employee(EmployeeRole.ADMIN, "ADM001", "admin").id
        manager = seed.employee(EmployeeRole.MANAGER, "MGR001", "manager").id

        val d1 = document("Rechnung-Alpha.pdf", "INVOICE", "2026-03-05T10:00:00", admin, ocrText = "Ihre Rechnung von Telekom")
        seed.invoice(
            sourceDocumentId = d1,
            sellerName = "Alpha GmbH",
            invoiceNumber = "RE-1",
            issueDate = at("2026-02-01T00:00:00"),
            taxInclusiveTotal = BigDecimal("50.00"),
        )
        seed.invoice(sourceDocumentId = d1, sellerName = "Beta AG", invoiceNumber = "RE-2", taxInclusiveTotal = BigDecimal("150.00"))
        seed.updateProcessingStatus(d1, ProcessingStatus.COMPLETED)

        val d2 = document("beleg.pdf", "INVOICE", "2026-03-06T10:00:00", manager)
        seed.legacyInvoiceMetadata(d2, vendorName = "Stadtwerke", invoiceDate = at("2026-01-15T00:00:00"), grossAmount = BigDecimal("100.10"))

        val d3 = document("auszug-april.pdf", "BANK_STATEMENT", "2026-04-02T10:00:00", admin)
        seed.bankStatement(sourceDocumentId = d3, statementDate = at("2026-03-31T00:00:00"))
        seed.bankStatementMetadata(
            d3,
            bankName = "Sparkasse KölnBonn",
            statementNumber = "AZ-7",
            statementDate = at("2026-04-30T00:00:00"),
            closingBalance = BigDecimal("100.10"),
        )

        val d4 = document("auszug-feb.pdf", "BANK_STATEMENT", "2026-03-20T10:00:00", manager)
        seed.bankStatementMetadata(
            d4,
            bankName = "Volksbank",
            statementNumber = "AZ-8",
            statementDate = at("2026-02-28T00:00:00"),
            closingBalance = BigDecimal("9.00"),
        )

        val d5 = document("scan.pdf", "INVOICE", "2026-03-31T23:59:59.999999", admin)
        seed.updateProcessingStatus(d5, ProcessingStatus.REVIEWED)

        val d6 = document("vertrag-alpha.pdf", "CONTRACTS", "2026-04-01T00:00:00", manager)
        seed.softDelete(d6)

        // Same upload instant as d2; its normalized invoice date wins over an earlier legacy one.
        val d7 = document("gamma.pdf", "INVOICE", "2026-03-06T10:00:00", admin)
        seed.invoice(
            sourceDocumentId = d7,
            sellerName = "Gamma KG",
            invoiceNumber = "RE-3",
            issueDate = at("2026-03-10T00:00:00"),
            taxInclusiveTotal = BigDecimal("100.11"),
        )
        seed.legacyInvoiceMetadata(d7, invoiceDate = at("2026-01-01T00:00:00"))
        seed.updateProcessingStatus(d7, ProcessingStatus.FAILED)

        // An invoice without a date or amount: the date falls through, the amount bound ignores it.
        val d8 = document("eigenbeleg.pdf", "EIGENBELEG", "2026-12-31T23:00:00", manager)
        seed.invoice(sourceDocumentId = d8, sellerName = "Ohne Datum")

        seed.createLink(d1, d3, admin, at("2026-04-03T10:00:00"))
    }

    /** Every filter of the contract, each as a change to the filter it is applied to. */
    private val singles: List<Pair<String, (DocumentSearchFilter) -> DocumentSearchFilter>> by lazy {
        listOf(
            "inactive too" to { f -> f.copy(activeOnly = false) },
            "fileType INVOICE" to { f -> f.copy(fileType = "INVOICE") },
            "fileType BANK_STATEMENT" to { f -> f.copy(fileType = "BANK_STATEMENT") },
            "fileType blank" to { f -> f.copy(fileType = "") },
            "status COMPLETED" to { f -> f.copy(processingStatuses = listOf(ProcessingStatus.COMPLETED)) },
            "status NONE+FAILED" to { f -> f.copy(processingStatuses = listOf(ProcessingStatus.NONE, ProcessingStatus.FAILED)) },
            "status empty" to { f -> f.copy(processingStatuses = emptyList()) },
            "month 2026-03" to { f -> f.copy(month = "2026-03") },
            "month 2026-01" to { f -> f.copy(month = "2026-01") },
            "month 2026-12" to { f -> f.copy(month = "2026-12") },
            "month unparsable" to { f -> f.copy(month = "März 2026") },
            "fromDate" to { f -> f.copy(fromDate = at("2026-03-06T00:00:00")) },
            "toDate" to { f -> f.copy(toDate = at("2026-03-31T23:59:59.999999")) },
            "uploadedBy admin" to { f -> f.copy(uploadedBy = admin) },
            "uploadedBy manager" to { f -> f.copy(uploadedBy = manager) },
            "searchTerm alpha" to { f -> f.copy(searchTerm = "alpha") },
            "searchTerm telekom" to { f -> f.copy(searchTerm = "TELEKOM") },
            "searchTerm sparkasse" to { f -> f.copy(searchTerm = "SPARKASSE") },
            "searchTerm blank" to { f -> f.copy(searchTerm = "   ") },
            "vendorName beta" to { f -> f.copy(vendorName = "beta") },
            "vendorName legacy only" to { f -> f.copy(vendorName = "stadtwerke") },
            "invoiceNumber RE-2" to { f -> f.copy(invoiceNumber = "RE-2") },
            "minAmount 100.10" to { f -> f.copy(minAmount = BigDecimal("100.10")) },
            "maxAmount 100.10" to { f -> f.copy(maxAmount = BigDecimal("100.10")) },
            "minAmount 10" to { f -> f.copy(minAmount = BigDecimal("10")) },
            "maxAmount 9.00" to { f -> f.copy(maxAmount = BigDecimal("9.00")) },
            "bankName kasse" to { f -> f.copy(bankName = "kasse") },
            "statementNumber AZ-8" to { f -> f.copy(statementNumber = "AZ-8") },
        )
    }

    private fun actual(filter: DocumentSearchFilter): Pair<Set<String>, Long> =
        seed.read {
            val records = seed.repository<DocumentRecordRepository>()
            records.search(filter, offset = 0, limit = Int.MAX_VALUE).map { names.getValue(it.id) }.toSet() to records.count(filter)
        }

    private fun assertParity(
        name: String,
        filter: DocumentSearchFilter,
    ): Set<String> {
        val (expectedFiles, expectedTotal) = recorded.getValue(name)
        val (actualFiles, actualTotal) = actual(filter)
        assertEquals(expectedFiles, actualFiles, "documents for $name")
        assertEquals(expectedTotal, actualTotal.toString(), "total for $name")
        return expectedFiles
    }

    @Test
    fun `every filter alone returns what the Exposed search returned`() {
        val all = assertParity("no filter", DocumentSearchFilter())
        val results = singles.map { (name, apply) -> name to assertParity(name, apply(DocumentSearchFilter())) }

        assertEquals(7, all.size, "the matrix has seven active documents (of eight)")
        val narrowing = results.count { (_, files) -> files.isNotEmpty() && files != all }
        assertTrue(narrowing >= 20, "the matrix must discriminate, not compare empty or full sets: $results")
    }

    @Test
    fun `every pair of filters returns what the Exposed search returned`() {
        singles.forEachIndexed { i, (firstName, first) ->
            singles.drop(i + 1).forEach { (secondName, second) ->
                assertParity("$firstName + $secondName", second(first(DocumentSearchFilter())))
            }
        }
    }

    @Test
    fun `unlinked candidates match the Exposed unlinked list when no Kassenbuch row links a document`() {
        val cases =
            listOf(
                UnlinkedDocumentFilter(),
                UnlinkedDocumentFilter(fileType = "BANK_STATEMENT", skipLinkFilter = true),
                UnlinkedDocumentFilter(fileType = "INVOICE"),
                UnlinkedDocumentFilter(excludeTypes = listOf("EIGENBELEG", "ZBON_REPORT")),
                UnlinkedDocumentFilter(search = "AUSZUG"),
                UnlinkedDocumentFilter(from = at("2026-03-06T10:00:00"), to = at("2026-03-31T23:59:59.999999")),
            )
        cases.forEach { filter ->
            val expectedFiles = recorded.getValue("unlinked $filter").first
            val actualFiles =
                seed.read {
                    seed
                        .repository<DocumentRecordRepository>()
                        .unlinkedCandidates(filter)
                        .map { names.getValue(it.id) }
                        .toSet()
                }
            assertEquals(expectedFiles, actualFiles, "unlinked for $filter")
        }
    }
}
