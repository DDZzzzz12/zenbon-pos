package org.example.project.repository

import org.example.project.features.document.domain.models.InvoiceHeader
import org.example.project.features.document.domain.repository.InvoiceRecordRepository
import org.example.project.testutils.seed.TestDbScope
import org.example.project.testutils.seed.documents.documentRow
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import java.math.BigDecimal
import java.util.UUID
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Pins `InvoiceRecordRepository.firstBySourceDocuments`, the batched counterpart of
 * `InvoiceRecordRepository.firstBySourceDocument` (on TestDb since step 5 S4j; documents through the production
 * `DocumentRecordRepository`).
 *
 * The document list renders up to 100 rows per page and needs each row's invoice. Doing that with a
 * per-row lookup is an N+1 on a paged endpoint, so the list uses one `IN` query per page instead —
 * and that query has to agree with the single-document lookup on every edge, or a list row would
 * show a different invoice than `GET /api/documents/{id}/invoice` returns for the same document.
 *
 * `source_document_id` is a plain, non-unique index (`InvoiceTable.init`), so "which invoice" is
 * decided by ordering: earliest by id, exactly as `firstBySourceDocument` does.
 */
@Tag("testdb")
@DisplayName("InvoiceRecordRepository — batched invoice lookup by source document")
class InvoiceSourceDocumentBatchTest {
    private lateinit var db: TestDbScope
    private val repo by lazy { db.seed.repository<InvoiceRecordRepository>() }
    private lateinit var adminId: UUID

    @BeforeEach
    fun setup() {
        db = TestDbScope.open()
        adminId = db.seed.admin().id
    }

    @AfterEach
    fun teardown() = db.close()

    private fun document(filename: String): Long = db.seed.documentRow(filename = filename, uploadedBy = adminId)

    /** A header with only the number, seller and gross set ([InvoiceHeader] has no defaults). */
    private fun header(
        invoiceNumber: String,
        sellerName: String,
        gross: BigDecimal?,
    ) = InvoiceHeader(
        eInvoiceFormat = null,
        extractionSource = "MANUAL",
        invoiceNumber = invoiceNumber,
        issueDate = null,
        dueDate = null,
        deliveryDate = null,
        currency = "EUR",
        invoiceTypeCode = "380",
        precedingInvoiceReference = null,
        buyerReference = null,
        sellerName = sellerName,
        sellerVatId = null,
        sellerTaxNumber = null,
        sellerStreet = null,
        sellerZip = null,
        sellerCity = null,
        sellerCountry = null,
        sellerPhone = null,
        sellerEmail = null,
        paymentIban = null,
        paymentReference = null,
        paymentTermsText = null,
        lineNetTotal = null,
        taxExclusiveTotal = null,
        taxTotal = null,
        taxInclusiveTotal = gross,
        amountDue = null,
    )

    @Test
    fun `returns the earliest invoice per document and agrees with the single lookup`() {
        var withTwo = 0L
        var withOne = 0L
        var withNone = 0L
        var firstInvoiceId = 0L

        withTwo = document("zwei-rechnungen.pdf")
        withOne = document("eine-rechnung.pdf")
        withNone = document("keine-rechnung.pdf")
        db.seed.write {
            firstInvoiceId = repo.create(withTwo, header("RE-ERSTE", "Erste GmbH", BigDecimal("100.00"))).id
            repo.create(withTwo, header("RE-ZWEITE", "Zweite GmbH", BigDecimal("200.00")))
            repo.create(withOne, header("RE-EINZEL", "Einzel GmbH", BigDecimal("300.00")))
            // A bare XRechnung with no PDF — must never be attributed to a document.
            repo.create(null, header("RE-OHNE-PDF", "Ohne PDF GmbH", null))
        }

        db.seed.read {
            val batch = repo.firstBySourceDocuments(listOf(withTwo, withOne, withNone))

            assertEquals(
                firstInvoiceId,
                batch[withTwo]?.id,
                "a document carrying two invoices must resolve to the earliest by id, like firstBySourceDocument",
            )
            assertEquals("RE-EINZEL", batch[withOne]?.header?.invoiceNumber)
            assertNull(batch[withNone], "a document with no invoice must be absent from the map, not mapped to a stray row")
            assertEquals(2, batch.size, "the source-less invoice must not appear under any document key")

            assertEquals(
                repo.firstBySourceDocument(withTwo)?.id,
                batch[withTwo]?.id,
                "the batched and single lookups must not disagree",
            )
        }
    }

    @Test
    fun `an empty id list issues no query and returns an empty map`() {
        db.seed.read {
            assertTrue(repo.firstBySourceDocuments(emptyList()).isEmpty())
        }
    }
}
