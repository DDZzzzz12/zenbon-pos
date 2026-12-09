package org.example.project.features.document

import app.cash.sqldelight.db.SqlDriver
import kotlinx.datetime.LocalDateTime
import org.example.project.db.DatabaseEngine
import org.example.project.features.allocation.data.repository.AllocationRepositoryImpl
import org.example.project.features.document.data.repository.BankStatementRecordRepositoryImpl
import org.example.project.features.document.data.repository.DocumentRecordRepositoryImpl
import org.example.project.features.document.data.repository.InvoiceRecordRepositoryImpl
import org.example.project.features.document.data.service.DocumentViewLoader
import org.example.project.features.document.data.service.InvoiceAggregateLoader
import org.example.project.features.document.data.service.InvoiceStornoResolver
import org.example.project.features.document.domain.mapper.DocumentViewParts
import org.example.project.features.document.domain.repository.BankTransactionRow
import org.example.project.features.employee.data.repository.EmployeeRepositoryImpl
import org.example.project.features.kassenbuch.data.repository.KassenbuchRecordRepositoryImpl
import org.example.project.features.kassenbuch.data.service.KassenbuchDocumentLinkResolver
import org.example.project.testutils.CountingSqlDriver
import org.example.project.testutils.seed.TestDbScope
import org.example.project.testutils.seed.TestSeed
import org.example.project.testutils.seed.documents.bankStatement
import org.example.project.testutils.seed.documents.createDocument
import org.example.project.testutils.seed.documents.createLink
import org.example.project.testutils.seed.documents.invoice
import org.example.project.testutils.seed.documents.legacyInvoiceMetadata
import org.example.project.testutils.seed.documents.replaceTransactions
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
 * [DocumentViewLoader.load] issues a fixed number of statements per page, whatever its size: the lazy
 * entity graph it replaces cost several queries per document (uploader, links, legacy rows, Kassenbuch).
 *
 * Every seeded document has the same shape (a normalized invoice, a legacy invoice row, a normalized bank
 * statement with one entry and a link to one shared bank-statement document), so each batched read is
 * non-empty on both pages and the two counts are directly comparable. One statement per document is what
 * lets the counts catch a per-statement entry load: 1 statement against 50.
 *
 * Statements are counted by a [CountingSqlDriver] under the record, invoice, bank-statement, allocation, employee
 * and Kassenbuch repositories (links, link ends, legacy rows, uploader numbers, the normalized invoice and its
 * aggregate, the normalized bank statement and its entries, the allocation counts, the Kassenbuch link summaries), on
 * TestDb (step 5 S4f). On H2 an Exposed interceptor counted a second side and pinned that no Exposed read was left; on
 * the engine there is no Exposed, so that side is gone and the shared queries are all there is to count.
 */
@Tag("testdb")
@DisplayName("DocumentViewLoader — fixed query count per page")
class DocumentViewLoaderQueryCountTest {
    private lateinit var db: TestDbScope
    private lateinit var legacy: TestSeed
    private lateinit var bridged: CountingSqlDriver
    private lateinit var documents: DocumentRecordRepositoryImpl
    private lateinit var loader: DocumentViewLoader
    private lateinit var adminId: UUID

    @BeforeEach
    fun setup() {
        db = TestDbScope.open()
        legacy = db.seed
        bridged = CountingSqlDriver(db.engine.driver)
        val counted =
            object : DatabaseEngine by db.engine {
                override val driver: SqlDriver = bridged
            }
        documents = DocumentRecordRepositoryImpl(counted, ::currentTimeStamp)
        val invoices = InvoiceRecordRepositoryImpl(counted, ::currentTimeStamp)
        loader =
            DocumentViewLoader(
                documents,
                AllocationRepositoryImpl(counted, ::currentTimeStamp),
                invoices,
                InvoiceAggregateLoader(invoices, InvoiceStornoResolver(invoices)),
                BankStatementRecordRepositoryImpl(counted, ::currentTimeStamp),
                EmployeeRepositoryImpl(counted),
                KassenbuchDocumentLinkResolver(KassenbuchRecordRepositoryImpl(counted)),
            )
        adminId = db.seed.admin().id
    }

    @AfterEach
    fun teardown() {
        if (::db.isInitialized) db.close()
    }

    @Test
    fun `one document and fifty documents cost the same number of statements, on the shared queries`() {
        val ids = seed(count = 51)

        val single = statementsFor(ids.take(1))
        val fifty = statementsFor(ids.drop(1))

        assertTrue(single.bridged.any { "kassenbuch_header" in it }, "the Kassenbuch link read is a bridged read:\n${single.bridged}")
        assertTrue(single.bridged.any { "document_links" in it }, "the bridged side was captured:\n${single.bridged}")
        assertTrue(single.bridged.any { "employees" in it }, "the uploader lookup is a bridged read:\n${single.bridged}")
        assertTrue(single.bridged.any { "payment_allocation" in it }, "the allocation counts are a bridged read:\n${single.bridged}")
        assertTrue(
            single.bridged.any { "bank_statement_transaction" in it },
            "the statement entries are a bridged read:\n${single.bridged}",
        )
        assertEquals(single.bridged.size, fifty.bridged.size, "bridged statements for 1 document:\n${single.bridged}\nfor 50:\n${fifty.bridged}")
    }

    /** The SQL [DocumentViewLoader.load] ran for [ids]. */
    private data class Statements(
        val bridged: List<String>,
    )

    private fun statementsFor(ids: List<Long>): Statements =
        db.seed.read {
            val page = documents.findByIds(ids).values.toList()
            assertEquals(ids.size, page.size)
            bridged.clear()
            val views = loader.load(page, DocumentViewParts.DETAIL)
            assertEquals(ids.toSet(), views.keys)
            Statements(bridged = bridged.captured.toList())
        }

    private fun seed(count: Int): List<Long> {
        val statement = document("auszug.pdf", "BANK_STATEMENT")
        return (1..count).map { n ->
            val id = document("rechnung-$n.pdf", "INVOICE")
            legacy.invoice(sourceDocumentId = id, invoiceNumber = "RE-$n")
            legacy.legacyInvoiceMetadata(documentId = id, invoiceNumber = "ALT-$n")
            legacy.createLink(documentId = id, bankStatementDocumentId = statement, linkedBy = adminId, linkedAt = AT)
            normalizedStatement(sourceDocumentId = id, n = n)
            id
        }
    }

    /** A normalized statement of [sourceDocumentId] with one entry, through the production repository. */
    private fun normalizedStatement(
        sourceDocumentId: Long,
        n: Int,
    ) {
        val statement = legacy.bankStatement(sourceDocumentId = sourceDocumentId, format = "camt053", statementNumber = "ST-$n")
        legacy.replaceTransactions(
            statement.id,
            listOf(
                BankTransactionRow(
                    bookingDate = AT,
                    valueDate = AT,
                    amount = BigDecimal("12.50"),
                    creditDebit = "CREDIT",
                ),
            ),
        )
    }

    private fun document(
        filename: String,
        fileType: String,
    ): Long =
        legacy
            .createDocument(
                filename = filename,
                fileType = fileType,
                filePath = "documents/$filename",
                fileSize = 1_024L,
                uploadedAt = AT,
                uploadedBy = adminId,
                contentHash = "hash-$filename",
            ).id

    private companion object {
        val AT = LocalDateTime(2026, 3, 1, 10, 0)
    }
}
