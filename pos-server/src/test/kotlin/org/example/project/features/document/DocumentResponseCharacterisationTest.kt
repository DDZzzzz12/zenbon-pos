package org.example.project.features.document

import kotlinx.coroutines.runBlocking
import kotlinx.datetime.LocalDateTime
import org.example.project.core.domain.dto.document.DocumentDto
import org.example.project.core.domain.enums.document.ProcessingStatus
import org.example.project.features.allocation.domain.models.AllocationMatchedBy
import org.example.project.features.allocation.domain.models.AllocationSourceKind
import org.example.project.features.allocation.domain.models.AllocationTargetKind
import org.example.project.features.document.domain.repository.BankStatementRecordRepository
import org.example.project.features.document.domain.repository.BankTransactionRow
import org.example.project.features.document.domain.service.DocumentManagementService
import org.example.project.testutils.seed.TestSeed
import org.example.project.testutils.seed.documents.bankStatement
import org.example.project.testutils.seed.documents.bankStatementMetadata
import org.example.project.testutils.seed.documents.createDocument
import org.example.project.testutils.seed.documents.invoice
import org.example.project.testutils.seed.documents.legacyInvoiceMetadata
import org.example.project.testutils.seed.documents.replaceTransactions
import org.example.project.testutils.seed.testDbApp
import org.example.project.utils.formatter.currentTimeStamp
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import org.koin.core.context.GlobalContext
import java.math.BigDecimal
import java.util.UUID
import kotlin.test.assertEquals

/**
 * Pins the document responses and the search filters no other test reaches, on today's code: the
 * uploader's employee number on the detail, list item and metadata; `allocationCount` on the detail
 * and list reads but 0 on write responses; the `uploadedBy`, `searchTerm`, legacy-bank and amount
 * filters; one row per document whatever its invoice count; and the month and `fromDate` bounds
 * together.
 *
 * Fixtures are written through the production repositories (the allocation as a row); the service
 * comes from the running application's Koin.
 */
@Tag("testdb")
@DisplayName("Document responses and search (characterisation)")
class DocumentResponseCharacterisationTest {
    private lateinit var repository: TestSeed

    private fun service(): DocumentManagementService = GlobalContext.get().get()

    private fun employeeId(username: String): UUID = repository.employeeByUsername(username).id

    private var minute = 0

    private fun document(
        name: String,
        fileType: String = "INVOICE",
        uploadedBy: String = "admin",
        uploadedAt: LocalDateTime = LocalDateTime(2026, 3, 1, 10, ++minute),
        ocrText: String? = null,
    ): Long =
        repository
            .createDocument(
                filename = name,
                fileType = fileType,
                filePath = "/nonexistent/$name",
                fileSize = 10L,
                uploadedAt = uploadedAt,
                uploadedBy = employeeId(uploadedBy),
                contentHash = "hash-$name",
                ocrText = ocrText,
            ).id

    private fun scenario(check: () -> Unit) =
        testDbApp(setupData = { db ->
            repository = db.seed
            db.seed.shop()
            db.seed.admin()
            db.seed.manager()
        }) { _, _ -> check() }

    private fun search(filter: DocumentDto.DocumentSearchFilterDto): DocumentDto.DocumentListResponseDto = runBlocking { service().searchDocuments(filter) }

    private fun ids(filter: DocumentDto.DocumentSearchFilterDto): Set<Long> = search(filter).items.map { it.id }.toSet()

    /**
     * As `AllocationCountsByDocumentTest`: one bank transaction allocated to [invoiceId]. The statement and its entry go
     * through `BankStatementRecordRepository`; the allocation is a row write (a historic MANUAL match, no allocation
     * service run).
     */
    private fun allocateOnce(invoiceId: Long) {
        val statement = repository.bankStatement(accountIban = "DE89370400440532013000")
        repository.replaceTransactions(
            statement.id,
            listOf(
                BankTransactionRow(
                    bookingDate = currentTimeStamp(),
                    valueDate = currentTimeStamp(),
                    amount = BigDecimal("50.0000"),
                    creditDebit = "DEBIT",
                ),
            ),
        )
        val bankTransactionId =
            repository.read {
                repository
                    .repository<BankStatementRecordRepository>()
                    .transactionsOf(statement.id)
                    .single()
                    .id
            }
        repository.rows.insert(
            "payment_allocation",
            "source_kind" to AllocationSourceKind.BANK_TRANSACTION.name,
            "bank_transaction_id" to bankTransactionId,
            "target_kind" to AllocationTargetKind.INVOICE.name,
            "invoice_id" to invoiceId,
            "amount" to BigDecimal("50.0000"),
            "matched_by" to AllocationMatchedBy.MANUAL.name,
            "created_at" to currentTimeStamp(),
            "created_by" to "admin",
        )
    }

    @Test
    fun `the detail, the list item and the metadata carry the uploader's employee number`() =
        scenario {
            val id = document("von-manager.pdf", uploadedBy = "manager")

            assertEquals("MGR001", runBlocking { service().getDocumentById(id) }.uploadedBy)
            assertEquals("MGR001", search(DocumentDto.DocumentSearchFilterDto()).items.single().uploadedBy)
            assertEquals("MGR001", runBlocking { service().getDocumentMetadata(id) }.uploadedBy)
        }

    @Test
    fun `only the detail read carries allocationCount, write responses carry 0`() =
        scenario {
            val id = document("bezahlt.pdf")
            val invoice = repository.invoice(sourceDocumentId = id, invoiceNumber = "RE-1").id
            allocateOnce(invoice)

            assertEquals(1, runBlocking { service().getDocumentById(id) }.allocationCount)
            assertEquals(1, search(DocumentDto.DocumentSearchFilterDto()).items.single().allocationCount)
            assertEquals(0, runBlocking { service().updateDocumentStatus(id, ProcessingStatus.REVIEWED) }.allocationCount)
            assertEquals(0, runBlocking { service().updateMetadata(id, """{"k":1}""") }.allocationCount)
        }

    @Test
    fun `search by uploadedBy returns only that employee's documents`() =
        scenario {
            val byAdmin = document("admin-1.pdf", uploadedBy = "admin")
            val byManager = document("manager-1.pdf", uploadedBy = "manager")
            val byManagerToo = document("manager-2.pdf", uploadedBy = "manager")

            val managers = search(DocumentDto.DocumentSearchFilterDto(uploadedBy = employeeId("manager").toString()))
            assertEquals(setOf(byManager, byManagerToo), managers.items.map { it.id }.toSet())
            assertEquals(2L, managers.total)
            assertEquals(setOf(byAdmin), ids(DocumentDto.DocumentSearchFilterDto(uploadedBy = employeeId("admin").toString())))
        }

    @Test
    fun `searchTerm reaches filename, OCR text, the invoice seller and the legacy bank name`() =
        scenario {
            val byFilename = document("zebra-scan.pdf")
            val byOcr = document("scan-2.pdf", ocrText = "Lieferung der Zebra GmbH")
            val bySeller = document("scan-3.pdf")
            val byBankName = document("scan-4.pdf", fileType = "BANK_STATEMENT")
            val byLegacyVendor = document("scan-5.pdf")
            document("scan-6.pdf", ocrText = "nichts")
            repository.invoice(sourceDocumentId = bySeller, sellerName = "Zebra Handel")
            repository.bankStatementMetadata(documentId = byBankName, bankName = "Zebrabank")
            repository.legacyInvoiceMetadata(documentId = byLegacyVendor, vendorName = "Zebra Legacy")

            val found = search(DocumentDto.DocumentSearchFilterDto(searchTerm = "zEBRa"))
            assertEquals(
                setOf(byFilename, byOcr, bySeller, byBankName),
                found.items.map { it.id }.toSet(),
                "the legacy invoice vendor is not a searchTerm target",
            )
            assertEquals(4L, found.total)
            assertEquals(6L, search(DocumentDto.DocumentSearchFilterDto(searchTerm = "  ")).total, "a blank term filters nothing")
        }

    @Test
    fun `bankName, statementNumber and an amount bound match the legacy bank leg, inclusively`() =
        scenario {
            val sparkasse = document("auszug-a.pdf", fileType = "BANK_STATEMENT")
            val volksbank = document("auszug-b.pdf", fileType = "BANK_STATEMENT")
            val exact = document("rechnung-c.pdf")
            val above = document("rechnung-d.pdf")
            repository.bankStatementMetadata(
                documentId = sparkasse,
                bankName = "Sparkasse Nord",
                statementNumber = "42",
                closingBalance = BigDecimal("100.10"),
            )
            repository.bankStatementMetadata(
                documentId = volksbank,
                bankName = "Volksbank",
                statementNumber = "43",
                closingBalance = BigDecimal("99.99"),
            )
            repository.invoice(sourceDocumentId = exact, taxInclusiveTotal = BigDecimal("100.1000"))
            repository.invoice(sourceDocumentId = above, taxInclusiveTotal = BigDecimal("100.1100"))

            assertEquals(setOf(sparkasse), ids(DocumentDto.DocumentSearchFilterDto(bankName = "sparkasse")))
            assertEquals(setOf(sparkasse), ids(DocumentDto.DocumentSearchFilterDto(statementNumber = "42")))
            assertEquals(emptySet(), ids(DocumentDto.DocumentSearchFilterDto(statementNumber = "4")), "statementNumber is equality")
            assertEquals(
                setOf(sparkasse, exact),
                ids(DocumentDto.DocumentSearchFilterDto(minAmount = "100.10", maxAmount = "100.10")),
                "both bounds are inclusive on the closing balance and the invoice gross",
            )
            assertEquals(setOf(sparkasse, exact, above), ids(DocumentDto.DocumentSearchFilterDto(minAmount = "100.10")))
            assertEquals(setOf(sparkasse, volksbank, exact), ids(DocumentDto.DocumentSearchFilterDto(maxAmount = "100.10")))
        }

    @Test
    fun `two invoices on one document count it once`() =
        scenario {
            val id = document("sammel.pdf")
            repository.invoice(sourceDocumentId = id, invoiceNumber = "RE-1", sellerName = "Doppel AG")
            repository.invoice(sourceDocumentId = id, invoiceNumber = "RE-2", sellerName = "Doppel AG")

            listOf(
                DocumentDto.DocumentSearchFilterDto(vendorName = "doppel"),
                DocumentDto.DocumentSearchFilterDto(searchTerm = "doppel"),
            ).forEach { filter ->
                val result = search(filter)
                assertEquals(1L, result.total, filter.toString())
                assertEquals(listOf(id), result.items.map { it.id }, filter.toString())
            }
        }

    /**
     * `invoice ?: legacy` takes the **whole** record: a normalized invoice whose seller and total are
     * null is shown with those fields null, never filled in from the legacy row beside it. A per-field
     * merge would pass every test that fills both sides.
     */
    @Test
    fun `a normalized invoice wins as a whole record, even where its fields are null`() =
        scenario {
            val id = document("beide-modelle.pdf")
            repository.legacyInvoiceMetadata(
                documentId = id,
                vendorName = "Legacy Lieferant",
                invoiceNumber = "RE-ALT",
                grossAmount = BigDecimal("11.11"),
                iban = "DE02120300000000202051",
            )
            repository.invoice(sourceDocumentId = id, invoiceNumber = "RE-NEU")

            val detail = runBlocking { service().getDocumentById(id) }
            val fromDetail = checkNotNull(detail.invoiceMetadata)
            assertEquals(
                listOf<String?>("RE-NEU", null, null, null),
                listOf(fromDetail.invoiceNumber, fromDetail.vendorName, fromDetail.grossAmount, fromDetail.iban),
            )
            val fromMetadata = checkNotNull(runBlocking { service().getDocumentMetadata(id) }.invoiceMetadata)
            assertEquals(
                listOf<String?>("RE-NEU", null, null, null),
                listOf(fromMetadata.invoiceNumber, fromMetadata.vendorName, fromMetadata.grossAmount, fromMetadata.iban),
            )

            val item = search(DocumentDto.DocumentSearchFilterDto()).items.single()
            assertEquals(listOf<String?>("RE-NEU", null, null, null), listOf(item.reference, item.vendorName, item.amount, item.iban))
            assertEquals(true, item.hasInvoice)
        }

    /** The bank-statement twin: a normalized statement with null fields shadows a filled legacy row whole. */
    @Test
    fun `a normalized bank statement wins as a whole record, even where its fields are null`() =
        scenario {
            val id = document("auszug-beide.pdf", fileType = "BANK_STATEMENT")
            repository.bankStatementMetadata(
                documentId = id,
                bankName = "Alte Bank",
                statementNumber = "9",
                closingBalance = BigDecimal("50.00"),
                statementDate = LocalDateTime(2026, 3, 31, 0, 0),
            )
            repository.bankStatement(sourceDocumentId = id, statementNumber = "NEU-1")

            val fromDetail = checkNotNull(runBlocking { service().getDocumentById(id) }.bankStatementMetadata)
            assertEquals(
                listOf<String?>("NEU-1", null, null, null),
                listOf(fromDetail.statementNumber, fromDetail.bankName, fromDetail.closingBalance, fromDetail.statementDate),
            )
            val fromMetadata = checkNotNull(runBlocking { service().getDocumentMetadata(id) }.bankStatementMetadata)
            assertEquals(
                listOf<String?>("NEU-1", null, null, null),
                listOf(fromMetadata.statementNumber, fromMetadata.bankName, fromMetadata.closingBalance, fromMetadata.statementDate),
            )

            val item = search(DocumentDto.DocumentSearchFilterDto()).items.single()
            assertEquals(listOf<String?>(null, null, null), listOf(item.bankName, item.closingBalance, item.statementDate))
        }

    @Test
    fun `month and fromDate together bound by the later start`() =
        scenario {
            document("februar.pdf", uploadedAt = LocalDateTime(2026, 2, 25, 10, 0))
            val early = document("maerz-frueh.pdf", uploadedAt = LocalDateTime(2026, 3, 10, 10, 0))
            val late = document("maerz-spaet.pdf", uploadedAt = LocalDateTime(2026, 3, 20, 10, 0))
            document("april.pdf", uploadedAt = LocalDateTime(2026, 4, 1, 0, 0))

            assertEquals(setOf(early, late), ids(DocumentDto.DocumentSearchFilterDto(month = "2026-03")))
            assertEquals(setOf(late), ids(DocumentDto.DocumentSearchFilterDto(month = "2026-03", fromDate = "2026-03-15")))
            assertEquals(setOf(early, late), ids(DocumentDto.DocumentSearchFilterDto(month = "2026-03", fromDate = "2026-02-01")))
            assertEquals(setOf(early), ids(DocumentDto.DocumentSearchFilterDto(month = "2026-03", toDate = "2026-03-15")))
        }
}
