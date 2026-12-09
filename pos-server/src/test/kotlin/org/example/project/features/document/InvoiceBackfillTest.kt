package org.example.project.features.document

import kotlinx.datetime.LocalDateTime
import org.example.project.features.document.data.service.InvoiceBackfill
import org.example.project.features.document.domain.repository.DocumentRecordRepository
import org.example.project.features.document.domain.repository.InvoiceRecordRepository
import org.example.project.testutils.seed.TestDbScope
import org.example.project.testutils.seed.TestSeed
import org.example.project.testutils.seed.documents.bookingOf
import org.example.project.testutils.seed.documents.createDocument
import org.example.project.testutils.seed.documents.invoiceBySourceDocument
import org.example.project.testutils.seed.documents.replaceLegacyInvoiceMetadata
import org.example.project.utils.formatter.currentTimeStamp
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import java.math.BigDecimal
import java.util.UUID
import kotlin.test.assertEquals
import kotlin.test.assertNull

/**
 * Pins the one-shot copy of legacy `document_invoice_metadata` rows into the normalized model.
 *
 * The property that matters most is idempotency: the backfill runs on every server start, keyed on
 * the existing `source_document_id` link.
 */
@Tag("testdb")
class InvoiceBackfillTest {
    /** `InvoiceBackfill` on the scope's repositories, in the caller's write transaction (as the boot sweep runs it). */
    private fun backfill() = repo.write { InvoiceBackfill(repo.repository<InvoiceRecordRepository>(), repo.repository<DocumentRecordRepository>()).run() }

    private lateinit var repo: TestSeed

    /** Creates a document plus a legacy metadata row through the OLD API. Returns the document id. */
    private fun legacyInvoice(
        uploadedBy: UUID,
        grossAmount: BigDecimal?,
        vendorName: String?,
    ): Long {
        val doc =
            repo.createDocument(
                filename = "Rechnung_test.pdf",
                fileType = "INVOICE",
                filePath = "/tmp/test-${System.nanoTime()}.pdf",
                fileSize = 1024L,
                uploadedAt = currentTimeStamp(),
                uploadedBy = uploadedBy,
                contentHash = "hash-${System.nanoTime()}",
            )
        repo.replaceLegacyInvoiceMetadata(
            doc.id,
            mapOf(
                "gross_amount" to grossAmount,
                "vendor_name" to vendorName,
            ),
        )
        return doc.id
    }

    @Test
    fun `an old metadata row becomes an invoice linked to its document`() {
        var admin: UUID? = null
        TestDbScope.open().use { db ->
            repo = db.seed
            db.seed.shop()
            admin = db.seed.admin().id
            val docId = legacyInvoice(admin!!, BigDecimal("3.75"), "Deutsche Post AG")

            val report = backfill()

            assertEquals(1, report.migrated)
            val invoice = repo.invoiceBySourceDocument(docId)!!
            assertEquals(docId, invoice.sourceDocumentId)
            assertEquals("Deutsche Post AG", invoice.header.sellerName)
            assertEquals(BigDecimal("3.7500"), invoice.header.taxInclusiveTotal)
            assertEquals("MANUAL", invoice.header.extractionSource)
        }
    }

    @Test
    fun `running the backfill twice does not duplicate invoices`() {
        var admin: UUID? = null
        TestDbScope.open().use { db ->
            repo = db.seed
            db.seed.shop()
            admin = db.seed.admin().id
            val docId = legacyInvoice(admin!!, BigDecimal("10.00"), "ACME")

            assertEquals(1, backfill().migrated)
            val second = backfill()

            assertEquals(0, second.migrated)
            assertEquals(1, second.skippedExisting)
            assertEquals(
                1,
                db.sql.long("SELECT count(*) FROM invoice WHERE source_document_id = ?", docId).toInt(),
            )
        }
    }

    // 96 of the 97 production rows look like this: a gross amount and nothing else. The backfill
    // must still produce an invoice — dropping them would lose the document link.
    @Test
    fun `a legacy row whose fields are all null still produces an invoice`() {
        var admin: UUID? = null
        TestDbScope.open().use { db ->
            repo = db.seed
            db.seed.shop()
            admin = db.seed.admin().id
            val docId = legacyInvoice(admin!!, grossAmount = null, vendorName = null)

            assertEquals(1, backfill().migrated)
            val invoice = repo.invoiceBySourceDocument(docId)!!
            assertNull(invoice.header.sellerName)
            assertNull(invoice.header.taxInclusiveTotal)
            assertNull(repo.bookingOf(invoice.id))
        }
    }

    /**
     * The DATEV booking fields belong on the separate booking row, not on the invoice header. A row
     * carrying none of them must not get an empty booking row at all.
     */
    @Test
    fun `legacy DATEV booking fields land on the booking row`() {
        var admin: UUID? = null
        TestDbScope.open().use { db ->
            repo = db.seed
            db.seed.shop()
            admin = db.seed.admin().id
            val docId = legacyInvoice(admin!!, BigDecimal("20.00"), "ACME")
            repo.replaceLegacyInvoiceMetadata(
                docId,
                mapOf(
                    "account_no" to "3400",
                    "bp_account_no" to "70001",
                    "booking_text" to "Wareneinkauf",
                    "bu_code" to "9",
                ),
            )

            assertEquals(1, backfill().migrated)

            val booking = repo.bookingOf(repo.invoiceBySourceDocument(docId)!!.id)!!
            assertEquals("3400", booking.accountNo)
            assertEquals("70001", booking.bpAccountNo)
            assertEquals("Wareneinkauf", booking.bookingText)
            assertEquals("9", booking.buCode)
        }
    }

    /**
     * Every mapped scalar, asserted individually against a distinct recognisable value.
     *
     * Silent field loss is the defect class this sub-project exists to remove, and a transposed
     * mapping — `net_amount` landing in `taxTotal`, `supplier_zip` in `sellerCity` — passes every
     * other test in this class. No two source values are equal, so a swap cannot accidentally
     * match. Written and read in separate transactions: within one, the former Exposed identity map could
     * serve the entity from memory rather than from the columns it actually wrote.
     */
    @Test
    fun `every mapped legacy scalar reaches its destination`() {
        var admin: UUID? = null
        TestDbScope.open().use { db ->
            repo = db.seed
            db.seed.shop()
            admin = db.seed.admin().id
            val docId =
                run {
                    val id = legacyInvoice(admin!!, BigDecimal("119.00"), "Deutsche Post AG")
                    // The legacy update is a full replace — an omitted argument nulls its column,
                    // so every value under test has to be in this one call.
                    repo.replaceLegacyInvoiceMetadata(
                        id,
                        mapOf(
                            "vendor_name" to "Deutsche Post AG",
                            "gross_amount" to BigDecimal("119.00"),
                            "invoice_number" to "RE-2026-0815",
                            "invoice_date" to LocalDateTime(2026, 1, 2, 3, 4, 5),
                            "due_date" to LocalDateTime(2026, 2, 3, 4, 5, 6),
                            "delivery_date" to LocalDateTime(2026, 3, 4, 5, 6, 7),
                            "currency" to "CHF",
                            "net_amount" to BigDecimal("100.00"),
                            "tax_amount" to BigDecimal("19.00"),
                            "vat_id" to "DE111222333",
                            "supplier_street" to "Poststraße 7",
                            "supplier_zip" to "20095",
                            "supplier_city" to "Hamburg",
                            "supplier_country" to "DE",
                            "supplier_phone" to "+49 40 1111111",
                            "supplier_email" to "billing@post.example",
                            "iban" to "DE02120300000000202051",
                            "payment_reference" to "VZ-4711",
                            "payment_conditions_text" to "30 Tage netto",
                            // Booking decisions — these must land on the booking row, not the header.
                            "account_no" to "3400",
                            "bp_account_no" to "70001",
                            "bu_code" to "9",
                            "booking_text" to "Wareneinkauf Porto",
                            "cost_category_id" to "KST100",
                            "cost_category_id2" to "KST200",
                            "cost_amount" to BigDecimal("42.00"),
                            "type_of_receivable" to "Lieferantenkredit",
                            "payment_dunning_block" to true,
                            "paid_at" to LocalDateTime(2026, 4, 5, 6, 7, 8),
                        ),
                    )

                    assertEquals(1, backfill().migrated)
                    id
                }

            val invoice = repo.invoiceBySourceDocument(docId)!!

            assertEquals(docId, invoice.sourceDocumentId)
            assertEquals("MANUAL", invoice.header.extractionSource)
            assertEquals("RE-2026-0815", invoice.header.invoiceNumber)
            assertEquals(LocalDateTime(2026, 1, 2, 3, 4, 5), invoice.header.issueDate)
            assertEquals(LocalDateTime(2026, 2, 3, 4, 5, 6), invoice.header.dueDate)
            assertEquals(LocalDateTime(2026, 3, 4, 5, 6, 7), invoice.header.deliveryDate)
            assertEquals("CHF", invoice.header.currency)
            assertEquals("Deutsche Post AG", invoice.header.sellerName)
            assertEquals("DE111222333", invoice.header.sellerVatId)
            assertEquals("Poststraße 7", invoice.header.sellerStreet)
            assertEquals("20095", invoice.header.sellerZip)
            assertEquals("Hamburg", invoice.header.sellerCity)
            assertEquals("DE", invoice.header.sellerCountry)
            assertEquals("+49 40 1111111", invoice.header.sellerPhone)
            assertEquals("billing@post.example", invoice.header.sellerEmail)
            assertEquals("DE02120300000000202051", invoice.header.paymentIban)
            assertEquals("VZ-4711", invoice.header.paymentReference)
            assertEquals("30 Tage netto", invoice.header.paymentTermsText)
            assertEquals(BigDecimal("100.0000"), invoice.header.taxExclusiveTotal)
            assertEquals(BigDecimal("19.0000"), invoice.header.taxTotal)
            assertEquals(BigDecimal("119.0000"), invoice.header.taxInclusiveTotal)

            val booking = repo.bookingOf(invoice.id)!!
            assertEquals("3400", booking.accountNo)
            assertEquals("70001", booking.bpAccountNo)
            assertEquals("9", booking.buCode)
            assertEquals("Wareneinkauf Porto", booking.bookingText)
            assertEquals("KST100", booking.costCategoryId)
            assertEquals("KST200", booking.costCategoryId2)
            assertEquals(BigDecimal("42.0000"), booking.costAmount)
            assertEquals("Lieferantenkredit", booking.typeOfReceivable)
            assertEquals(true, booking.paymentDunningBlock)
            assertEquals(LocalDateTime(2026, 4, 5, 6, 7, 8), booking.paidAt)
        }
    }
}
