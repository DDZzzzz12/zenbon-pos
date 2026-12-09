package org.example.project.repository

import org.example.project.core.domain.dto.document.DocumentDto
import org.example.project.features.allocation.domain.models.AllocationMatchedBy
import org.example.project.features.allocation.domain.models.AllocationSourceKind
import org.example.project.features.allocation.domain.models.AllocationTargetKind
import org.example.project.features.allocation.domain.repository.AllocationRepository
import org.example.project.features.document.data.repository.BankStatementRecordRepositoryImpl
import org.example.project.features.document.data.service.DocumentViewLoader
import org.example.project.features.document.data.service.InvoiceAggregateLoader
import org.example.project.features.document.data.service.InvoiceStornoResolver
import org.example.project.features.document.domain.mapper.DocumentViewParts
import org.example.project.features.document.domain.mapper.toListItemDto
import org.example.project.features.document.domain.repository.DocumentRecordRepository
import org.example.project.features.document.domain.repository.InvoiceRecordRepository
import org.example.project.features.document.domain.service.DocumentKassenbuchLinkResolver
import org.example.project.testutils.seed.TestDbScope
import org.example.project.testutils.seed.documents.documentRow
import org.example.project.testutils.seed.documents.invoice
import org.example.project.testutils.seed.documents.legacyInvoiceMetadata
import org.example.project.utils.formatter.currentTimeStamp
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import java.math.BigDecimal
import java.util.UUID
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * `AllocationRepository.bankTransactionCountsByDocuments`: how many bank transactions are allocated to each
 * document's invoice, for a whole page in one go. A reversed allocation is a **deleted row**
 * (`ReversalProcessor` and *Rückgängig* both delete), so the count needs no reversal filter — the test
 * reverses the way production does and expects the count to drop.
 *
 * On TestDb since step 5 S4j: documents and invoices through the production repositories; the bank transactions,
 * allocations and the frozen legacy invoice metadata are rows (shapes these tests choose; the allocation's
 * `created_at`, an Exposed client default, is written as now).
 */
@Tag("testdb")
@DisplayName("AllocationRepository — allocation counts by document")
class AllocationCountsByDocumentTest {
    private lateinit var db: TestDbScope
    private val allocations by lazy { db.seed.repository<AllocationRepository>() }
    private lateinit var adminId: UUID

    @BeforeEach
    fun setup() {
        db = TestDbScope.open()
        adminId = db.seed.admin().id
    }

    @AfterEach
    fun teardown() = db.close()

    private fun document(filename: String): Long = db.seed.documentRow(filename = filename, uploadedBy = adminId)

    private fun invoice(
        documentId: Long,
        number: String,
    ): Long = db.seed.invoice(sourceDocumentId = documentId, invoiceNumber = number).id

    /** A DEBIT of 50.00 on a fresh statement of `DE89370400440532013000`; its id. */
    private fun transactionRow(): Long {
        val now = currentTimeStamp()
        val statement = db.seed.rows.insert("bank_statement", "account_iban" to "DE89370400440532013000", "created_at" to now)
        return db.seed.rows.insert(
            "bank_statement_transaction",
            "statement_id" to statement,
            "booking_date" to now,
            "value_date" to now,
            "amount" to BigDecimal("50.0000"),
            "credit_debit" to "DEBIT",
        )
    }

    private fun allocate(
        invoiceId: Long,
        transactionId: Long,
    ): Long =
        db.seed.rows.insert(
            "payment_allocation",
            "source_kind" to AllocationSourceKind.BANK_TRANSACTION.name,
            "bank_transaction_id" to transactionId,
            "target_kind" to AllocationTargetKind.INVOICE.name,
            "invoice_id" to invoiceId,
            "amount" to BigDecimal("50.0000"),
            "matched_by" to AllocationMatchedBy.MANUAL.name,
            "created_by" to "admin",
            "created_at" to currentTimeStamp(),
        )

    private fun counts(ids: List<Long>): Map<Long, Int> = db.seed.read { allocations.bankTransactionCountsByDocuments(ids) }

    @Test
    fun `no invoice, an unallocated invoice, one allocation and two allocations are told apart in one batch`() {
        val none = document("keine.pdf")
        val unallocated = document("offen.pdf")
        val one = document("eine.pdf")
        val two = document("zwei.pdf")
        invoice(unallocated, "RE-0")
        val oneInvoice = invoice(one, "RE-1")
        val twoInvoice = invoice(two, "RE-2")
        allocate(oneInvoice, transactionRow())
        allocate(twoInvoice, transactionRow())
        allocate(twoInvoice, transactionRow())

        val counts = counts(listOf(none, unallocated, one, two))
        assertEquals(0, counts[none] ?: 0, "a document without an invoice has no allocations")
        assertEquals(0, counts[unallocated] ?: 0, "an invoice nobody paid has none")
        assertEquals(1, counts[one])
        assertEquals(2, counts[two])
    }

    @Test
    fun `a transaction split across the same invoice counts once`() {
        val doc = document("split.pdf")
        val invoice = invoice(doc, "RE-S")
        val tx = transactionRow()
        allocate(invoice, tx)
        allocate(invoice, tx)

        assertEquals(1, counts(listOf(doc))[doc])
    }

    @Test
    fun `a reversed allocation no longer counts`() {
        val doc = document("storniert.pdf")
        val invoice = invoice(doc, "RE-R")
        val allocationId = allocate(invoice, transactionRow())

        assertEquals(1, counts(listOf(doc))[doc])
        assertTrue(db.seed.write { allocations.delete(allocationId) })
        assertEquals(0, counts(listOf(doc))[doc] ?: 0)
    }

    @Test
    fun `an empty id list returns an empty map`() {
        assertTrue(counts(emptyList()).isEmpty())
    }

    @Test
    fun `the list item says hasInvoice only for a normalized invoice, not for the legacy metadata fallback`() {
        val normalized = document("normalisiert.pdf")
        val legacyOnly = document("legacy.pdf")
        invoice(normalized, "RE-N")
        db.seed.legacyInvoiceMetadata(documentId = legacyOnly, invoiceNumber = "RE-L")

        val documents = db.seed.repository<DocumentRecordRepository>()
        val invoices = db.seed.repository<InvoiceRecordRepository>()
        val aggregates = InvoiceAggregateLoader(invoices, InvoiceStornoResolver(invoices))
        val statements = BankStatementRecordRepositoryImpl(db.engine, ::currentTimeStamp)
        val views =
            DocumentViewLoader(
                documents,
                allocations,
                invoices,
                aggregates,
                statements,
                db.seed.repository(),
                DocumentKassenbuchLinkResolver { null },
            )

        fun item(id: Long): DocumentDto.DocumentListItemDto =
            db.seed.read {
                val record = documents.findById(id)!!
                record.toListItemDto(views.load(listOf(record), DocumentViewParts.LIST).getValue(id))
            }
        assertTrue(item(normalized).hasInvoice)
        assertEquals(false, item(legacyOnly).hasInvoice, "the legacy fallback fills the columns but is not an invoice row")
    }
}
