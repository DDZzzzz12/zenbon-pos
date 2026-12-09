package org.example.project.features.document

import org.example.project.features.document.domain.repository.InvoiceRecordRepository
import org.example.project.testutils.seed.TestDbScope
import org.example.project.testutils.seed.TestSeed
import org.example.project.testutils.seed.documents.createDocument
import org.example.project.testutils.seed.documents.invoice
import org.example.project.testutils.seed.documents.softDelete
import org.example.project.utils.formatter.currentTimeStamp
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import java.util.UUID
import kotlin.test.assertEquals

@Tag("testdb")
class InvoiceListQueryTest {
    private lateinit var repo: TestSeed

    /** Reads through the production repository, in one read transaction. */
    private fun <T> invoices(block: InvoiceRecordRepository.() -> T): T = repo.read { repo.repository<InvoiceRecordRepository>().block() }

    private fun document(
        uploadedBy: UUID,
        type: String = "INVOICE",
    ) = repo.createDocument(
        filename = "beleg-${System.nanoTime()}.pdf",
        fileType = type,
        filePath = "/tmp/${System.nanoTime()}.pdf",
        fileSize = 1024L,
        uploadedAt = currentTimeStamp(),
        uploadedBy = uploadedBy,
        contentHash = "hash-${System.nanoTime()}",
    )

    @Test
    fun `an invoice document with no invoice row is uncaptured`() {
        var admin: UUID? = null
        TestDbScope.open().use { db ->
            repo = db.seed
            db.seed.shop()
            admin = db.seed.admin().id
            document(admin!!)

            assertEquals(1, invoices { countUncapturedDocuments() })
            assertEquals(1, invoices { uncapturedDocuments(50, 0) }.size)
        }
    }

    @Test
    fun `capturing an invoice removes the document from the uncaptured list`() {
        var admin: UUID? = null
        TestDbScope.open().use { db ->
            repo = db.seed
            db.seed.shop()
            admin = db.seed.admin().id
            val doc = document(admin!!)
            repo.invoice(sourceDocumentId = doc.id, sellerName = "Metro AG")

            assertEquals(0, invoices { countUncapturedDocuments() })
        }
    }

    @Test
    fun `a non-invoice document is never uncaptured work`() {
        var admin: UUID? = null
        TestDbScope.open().use { db ->
            repo = db.seed
            db.seed.shop()
            admin = db.seed.admin().id
            document(admin!!, type = "ZBON_REPORT")
            document(admin!!, type = "EIGENBELEG")

            assertEquals(0, invoices { countUncapturedDocuments() })
        }
    }

    @Test
    fun `review state partitions the invoices`() {
        TestDbScope.open().use { db ->
            repo = db.seed
            repo.invoice(sellerName = "Unreviewed GmbH")
            repo.invoice(sellerName = "Reviewed GmbH").id.let { id ->
                repo.write { repo.repository<InvoiceRecordRepository>().markReviewed(id, currentTimeStamp()) }
            }

            assertEquals(1, invoices { countByReviewState(reviewed = false) })
            assertEquals(1, invoices { countByReviewState(reviewed = true) })
            assertEquals(2, invoices { countByReviewState(reviewed = null) })
        }
    }

    @Test
    fun `a bare XRechnung with no document still appears`() {
        TestDbScope.open().use { db ->
            repo = db.seed
            repo.invoice(sellerName = "XRechnung GmbH")

            // The whole point: no source document, so a document-keyed list would miss it.
            assertEquals(1, invoices { byReviewState(reviewed = false, 50, 0) }.size)
        }
    }

    @Test
    fun `a soft-deleted document is not uncaptured work`() {
        var admin: UUID? = null
        TestDbScope.open().use { db ->
            repo = db.seed
            db.seed.shop()
            admin = db.seed.admin().id
            val doc = document(admin!!)
            repo.softDelete(doc.id)

            assertEquals(0, invoices { countUncapturedDocuments() })
        }
    }

    /**
     * The specific bug `notExists` exists to prevent. `invoice.source_document_id` is deliberately
     * non-unique — one scanned PDF may hold several invoices — so a left join with a null check
     * would return the document once per invoice. Here it must simply not be uncaptured work at all,
     * and it must count once, not twice.
     */
    @Test
    fun `a document holding two invoices is captured, not counted twice`() {
        var admin: UUID? = null
        TestDbScope.open().use { db ->
            repo = db.seed
            db.seed.shop()
            admin = db.seed.admin().id
            val doc = document(admin!!)
            repo.invoice(sourceDocumentId = doc.id, sellerName = "Metro AG")
            repo.invoice(sourceDocumentId = doc.id, sellerName = "Metro AG")

            assertEquals(0, invoices { countUncapturedDocuments() })
            assertEquals(0, invoices { uncapturedDocuments(50, 0) }.size)
            // Both invoices are real and both must be listable.
            assertEquals(2, invoices { countByReviewState(reviewed = false) })
        }
    }
}
