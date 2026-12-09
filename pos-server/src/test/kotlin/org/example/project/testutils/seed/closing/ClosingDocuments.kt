package org.example.project.testutils.seed.closing

import kotlinx.datetime.LocalDateTime
import org.example.project.features.document.data.repository.DocumentRecordRepositoryImpl
import org.example.project.features.document.data.repository.InvoiceRecordRepositoryImpl
import org.example.project.features.document.data.service.InvoiceBackfill
import org.example.project.features.document.domain.models.DocumentRecord
import org.example.project.features.document.domain.models.InvoiceBookingChange
import org.example.project.features.document.domain.models.InvoiceBookingRecord
import org.example.project.features.document.domain.models.InvoiceHeader
import org.example.project.features.document.domain.models.InvoiceRecord
import org.example.project.features.document.domain.models.NewDocument
import org.example.project.features.document.domain.repository.DocumentRecordRepository
import org.example.project.features.document.domain.repository.InvoiceRecordRepository
import org.example.project.features.document.domain.repository.VatBreakdownRow
import org.example.project.testutils.seed.TestSeed
import org.example.project.utils.formatter.currentTimeStamp
import java.math.BigDecimal
import java.util.UUID

/**
 * The document and invoice fixtures of `testutils.LegacyDocumentFixtures` that the Kassenbuch DATEV tests use, on a
 * [TestSeed]'s engine (step 5 S4h): documents and normalized invoices through the production
 * `DocumentRecordRepository`/`InvoiceRecordRepository` (decision D4), and the frozen legacy
 * `document_invoice_metadata` row — which nothing in main code writes any more — through the row builder, column for
 * column as the legacy fixture's `updateInvoiceMetadata` left it. Each call is its own write transaction; the H2
 * fixture ran in the caller's.
 */
class ClosingDocuments(
    private val seed: TestSeed,
) {
    private fun documents(): DocumentRecordRepository = seed.repository()

    private fun invoices(): InvoiceRecordRepository = seed.repository()

    /** A `documents` row as an upload leaves it (`LegacyDocumentFixtures.create`). */
    @Suppress("LongParameterList") // the legacy fixture's signature
    fun create(
        filename: String,
        fileType: String,
        filePath: String,
        fileSize: Long,
        uploadedAt: LocalDateTime,
        uploadedBy: UUID,
        contentHash: String,
        mediaType: String = "application/pdf",
        metadataJson: String? = null,
    ): DocumentRecord {
        val document = NewDocument(filename, fileType, filePath, fileSize, uploadedAt, uploadedBy, contentHash, metadataJson, null, mediaType)
        // Inside a transaction of the engine (a fake `recordEigenbeleg`) the row joins it, as the H2 insert did.
        return if (seed.repository<org.example.project.db.DatabaseEngine>().transactor.isInTransaction()) {
            documents().create(document)
        } else {
            seed.write { documents().create(document) }
        }
    }

    /** Document [id]'s record, or null (`TestDocumentRows.find`). */
    fun find(id: Long): DocumentRecord? = seed.read { documents().findById(id) }

    /** A normalized invoice (`LegacyDocumentFixtures.createInvoice`), through `InvoiceRecordRepository.create`. */
    @Suppress("LongParameterList") // the legacy fixture's signature
    fun createInvoice(
        sourceDocumentId: Long? = null,
        eInvoiceFormat: String? = null,
        extractionSource: String = "MANUAL",
        invoiceNumber: String? = null,
        issueDate: LocalDateTime? = null,
        dueDate: LocalDateTime? = null,
        deliveryDate: LocalDateTime? = null,
        currency: String = "EUR",
        invoiceTypeCode: String = "380",
        precedingInvoiceReference: String? = null,
        buyerReference: String? = null,
        sellerName: String? = null,
        sellerVatId: String? = null,
        sellerTaxNumber: String? = null,
        sellerStreet: String? = null,
        sellerZip: String? = null,
        sellerCity: String? = null,
        sellerCountry: String? = null,
        sellerPhone: String? = null,
        sellerEmail: String? = null,
        paymentIban: String? = null,
        paymentReference: String? = null,
        paymentTermsText: String? = null,
        lineNetTotal: BigDecimal? = null,
        taxExclusiveTotal: BigDecimal? = null,
        taxTotal: BigDecimal? = null,
        taxInclusiveTotal: BigDecimal? = null,
        amountDue: BigDecimal? = null,
    ): InvoiceRecord =
        seed.write {
            invoices().create(
                sourceDocumentId,
                InvoiceHeader(
                    eInvoiceFormat,
                    extractionSource,
                    invoiceNumber,
                    issueDate,
                    dueDate,
                    deliveryDate,
                    currency,
                    invoiceTypeCode,
                    precedingInvoiceReference,
                    buyerReference,
                    sellerName,
                    sellerVatId,
                    sellerTaxNumber,
                    sellerStreet,
                    sellerZip,
                    sellerCity,
                    sellerCountry,
                    sellerPhone,
                    sellerEmail,
                    paymentIban,
                    paymentReference,
                    paymentTermsText,
                    lineNetTotal,
                    taxExclusiveTotal,
                    taxTotal,
                    taxInclusiveTotal,
                    amountDue,
                ),
            )
        }

    /** Replaces invoice [invoiceId]'s VAT breakdown (`LegacyDocumentFixtures.replaceVatBreakdown`). */
    fun replaceVatBreakdown(
        invoiceId: Long,
        rows: List<VatBreakdownRow>,
    ) = seed.write { invoices().replaceVatBreakdown(invoiceId, rows) }

    /** Creates or edits invoice [invoiceId]'s booking (`LegacyDocumentFixtures.upsertInvoiceBooking`); a null leaves a field. */
    @Suppress("LongParameterList") // the legacy fixture's signature
    fun upsertInvoiceBooking(
        invoiceId: Long,
        accountNo: String? = null,
        bpAccountNo: String? = null,
        buCode: String? = null,
        bookingText: String? = null,
        costCategoryId: String? = null,
        costCategoryId2: String? = null,
        costAmount: BigDecimal? = null,
    ): InvoiceBookingRecord =
        seed.write {
            invoices().upsertBooking(
                invoiceId,
                InvoiceBookingChange(accountNo, bpAccountNo, buCode, bookingText, costCategoryId, costCategoryId2, costAmount),
            )
        }

    /**
     * The legacy `document_invoice_metadata` row of document [documentId] (`LegacyDocumentFixtures.updateInvoiceMetadata`
     * on a document without one): the named values, `currency` EUR unless given, `payment_dunning_block` false; the
     * document's `updated_at` stamped as the fixture did. [extra] names further columns (`account_no` to "1200", …).
     */
    @Suppress("LongParameterList") // the legacy fixture's commonest columns, each optional
    fun updateInvoiceMetadata(
        documentId: Long,
        vendorName: String? = null,
        invoiceNumber: String? = null,
        invoiceDate: LocalDateTime? = null,
        dueDate: LocalDateTime? = null,
        netAmount: BigDecimal? = null,
        grossAmount: BigDecimal? = null,
        taxAmount: BigDecimal? = null,
        taxRate: BigDecimal? = null,
        currency: String? = null,
        accountNo: String? = null,
        bookingText: String? = null,
        extra: List<Pair<String, Any?>> = emptyList(),
    ): Long {
        val columns =
            listOf(
                "pdf_document_id" to documentId,
                "vendor_name" to vendorName,
                "invoice_number" to invoiceNumber,
                "invoice_date" to invoiceDate,
                "due_date" to dueDate,
                "net_amount" to netAmount,
                "gross_amount" to grossAmount,
                "tax_amount" to taxAmount,
                "tax_rate" to taxRate,
                "currency" to currency,
                "account_no" to accountNo,
                "booking_text" to bookingText,
                "payment_dunning_block" to false,
            ) + extra
        val id = seed.rows.insert("document_invoice_metadata", *columns.filter { it.second != null }.toTypedArray())
        seed.rows.update("documents", mapOf("updated_at" to currentTimeStamp()), mapOf("id" to documentId))
        return id
    }

    /** Soft-deletes (`false`) or reactivates document [id] (`DocumentRecordRepository.setActive`, which also stamps `updated_at`). */
    fun setActive(
        id: Long,
        active: Boolean,
    ) = check(seed.write { documents().setActive(id, active) }) { "no document $id" }

    /** Runs the production invoice backfill once (`testInvoiceBackfill().run()`). */
    fun runInvoiceBackfill() =
        seed.write {
            val engine = seed.repository<org.example.project.db.DatabaseEngine>()
            InvoiceBackfill(InvoiceRecordRepositoryImpl(engine, ::currentTimeStamp), DocumentRecordRepositoryImpl(engine, ::currentTimeStamp)).run()
        }
}
