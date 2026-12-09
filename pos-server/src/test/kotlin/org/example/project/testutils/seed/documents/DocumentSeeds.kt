package org.example.project.testutils.seed.documents

import kotlinx.datetime.LocalDateTime
import org.example.project.core.domain.enums.document.ProcessingStatus
import org.example.project.features.document.domain.models.BankStatementHeader
import org.example.project.features.document.domain.models.BankStatementMetadataValues
import org.example.project.features.document.domain.models.BankStatementRecord
import org.example.project.features.document.domain.models.DocumentLinkRecord
import org.example.project.features.document.domain.models.DocumentRecord
import org.example.project.features.document.domain.models.InvoiceBookingChange
import org.example.project.features.document.domain.models.InvoiceBookingRecord
import org.example.project.features.document.domain.models.InvoiceHeader
import org.example.project.features.document.domain.models.InvoiceRecord
import org.example.project.features.document.domain.models.LegacyBankStatementMetadataRecord
import org.example.project.features.document.domain.models.NewBankStatement
import org.example.project.features.document.domain.models.NewDocument
import org.example.project.features.document.domain.models.NewDocumentLink
import org.example.project.features.document.domain.repository.AllowanceChargeRow
import org.example.project.features.document.domain.repository.BankStatementRecordRepository
import org.example.project.features.document.domain.repository.BankTransactionRow
import org.example.project.features.document.domain.repository.DocumentRecordRepository
import org.example.project.features.document.domain.repository.InvoiceLineRow
import org.example.project.features.document.domain.repository.InvoiceRecordRepository
import org.example.project.features.document.domain.repository.VatBreakdownRow
import org.example.project.testutils.seed.TestSeed
import org.example.project.utils.formatter.currentTimeStamp
import java.math.BigDecimal
import java.util.UUID

// Documents and incoming invoices through the production repositories (step 5 S4f): the TestDb twins of
// `LegacyDocumentFixtures.create` and `.createInvoice`, parameter for parameter, each call one write transaction.

/** A `documents` row as an upload leaves it (`DocumentRecordRepository.create`); its id. */
fun TestSeed.documentRow(
    filename: String,
    uploadedBy: UUID,
    fileType: String = "INVOICE",
    filePath: String = "/nonexistent/$filename",
    fileSize: Long = 1024L,
    uploadedAt: LocalDateTime = currentTimeStamp(),
    contentHash: String = "hash-${System.nanoTime()}",
    metadataJson: String? = null,
    ocrText: String? = null,
    mediaType: String = "application/pdf",
): Long = document(NewDocument(filename, fileType, filePath, fileSize, uploadedAt, uploadedBy, contentHash, metadataJson, ocrText, mediaType))

/** `LegacyDocumentFixtures.create`, argument for argument: the stored row (`DocumentRecordRepository.create`). */
fun TestSeed.createDocument(
    filename: String,
    fileType: String,
    filePath: String,
    fileSize: Long,
    uploadedAt: LocalDateTime,
    uploadedBy: UUID,
    contentHash: String,
    metadataJson: String? = null,
    ocrText: String? = null,
    mediaType: String = "application/pdf",
): DocumentRecord =
    write {
        repository<DocumentRecordRepository>().create(
            NewDocument(filename, fileType, filePath, fileSize, uploadedAt, uploadedBy, contentHash, metadataJson, ocrText, mediaType),
        )
    }

/** `LegacyDocumentFixtures.createBankStatement`'s defaults, through `BankStatementRecordRepository.create`. */
@Suppress("LongParameterList")
fun TestSeed.bankStatement(
    sourceDocumentId: Long? = null,
    format: String = "manual",
    accountIban: String? = null,
    accountBic: String? = null,
    bankName: String? = null,
    accountNumber: String? = null,
    statementNumber: String? = null,
    legalSequenceNumber: String? = null,
    statementDate: LocalDateTime? = null,
    periodStart: LocalDateTime? = null,
    periodEnd: LocalDateTime? = null,
    openingBalance: BigDecimal? = null,
    closingBalance: BigDecimal? = null,
    currency: String = "EUR",
): BankStatementRecord =
    write {
        repository<BankStatementRecordRepository>().create(
            NewBankStatement(
                sourceDocumentId,
                BankStatementHeader(
                    format = format,
                    accountIban = accountIban,
                    accountBic = accountBic,
                    bankName = bankName,
                    accountNumber = accountNumber,
                    statementNumber = statementNumber,
                    legalSequenceNumber = legalSequenceNumber,
                    statementDate = statementDate,
                    periodStart = periodStart,
                    periodEnd = periodEnd,
                    openingBalance = openingBalance,
                    closingBalance = closingBalance,
                    currency = currency,
                ),
            ),
        )
    }

/**
 * A legacy `document_invoice_metadata` row (`LegacyDocumentFixtures.createInvoiceMetadata`'s common fields). The table
 * is frozen — read only as a fallback, written by nothing in production — so this is a row write of a historic shape.
 */
fun TestSeed.legacyInvoiceMetadata(
    documentId: Long,
    vendorName: String? = null,
    invoiceNumber: String? = null,
    invoiceDate: LocalDateTime? = null,
    grossAmount: BigDecimal? = null,
    netAmount: BigDecimal? = null,
    taxAmount: BigDecimal? = null,
    iban: String? = null,
    currency: String = "EUR",
): Long =
    rows.insert(
        "document_invoice_metadata",
        "iban" to iban,
        "pdf_document_id" to documentId,
        "vendor_name" to vendorName,
        "invoice_number" to invoiceNumber,
        "invoice_date" to invoiceDate,
        "gross_amount" to grossAmount,
        "net_amount" to netAmount,
        "tax_amount" to taxAmount,
        "currency" to currency,
    )

/**
 * `LegacyDocumentFixtures.updateInvoiceMetadata`'s full replace: the legacy row of [documentId] is deleted and written
 * again with exactly [columns] (column name to value; an omitted column is NULL, `currency` defaults to `EUR` and
 * `payment_dunning_block` to false, as the legacy writer left them). A row write of a frozen historic shape.
 */
fun TestSeed.replaceLegacyInvoiceMetadata(
    documentId: Long,
    columns: Map<String, Any?>,
): Long {
    rows.delete("document_invoice_metadata", mapOf("pdf_document_id" to documentId))
    val values = mapOf("currency" to "EUR", "payment_dunning_block" to false) + columns.filterValues { it != null } + ("pdf_document_id" to documentId)
    return rows.insert("document_invoice_metadata", *values.toList().toTypedArray())
}

/** `LegacyDocumentFixtures.createBankStatementMetadata`, through `DocumentRecordRepository.createBankStatementMetadata`. */
@Suppress("LongParameterList")
fun TestSeed.bankStatementMetadata(
    documentId: Long,
    bankName: String? = null,
    bic: String? = null,
    iban: String? = null,
    accountNumber: String? = null,
    statementNumber: String? = null,
    statementDate: LocalDateTime? = null,
    periodStart: LocalDateTime? = null,
    periodEnd: LocalDateTime? = null,
    openingBalance: BigDecimal? = null,
    closingBalance: BigDecimal? = null,
    currency: String? = null,
    transactionsJson: String? = null,
): LegacyBankStatementMetadataRecord =
    write {
        repository<DocumentRecordRepository>().createBankStatementMetadata(
            documentId,
            BankStatementMetadataValues(
                bankName = bankName,
                bic = bic,
                iban = iban,
                accountNumber = accountNumber,
                statementNumber = statementNumber,
                statementDate = statementDate,
                periodStart = periodStart,
                periodEnd = periodEnd,
                openingBalance = openingBalance,
                closingBalance = closingBalance,
                currency = currency,
                transactionsJson = transactionsJson,
            ),
        )
    }

/** `DocumentRecordRepository.updateProcessingStatus`, the only writer of the column. */
fun TestSeed.updateProcessingStatus(
    documentId: Long,
    status: ProcessingStatus,
): Boolean = write { repository<DocumentRecordRepository>().updateProcessingStatus(documentId, status) }

/** Soft-deletes document [documentId] (`DocumentRecordRepository.setActive(false)`). */
fun TestSeed.softDelete(documentId: Long): Boolean = write { repository<DocumentRecordRepository>().setActive(documentId, false) }

/** The stored invoice, or null (`InvoiceRecordRepository.findById`). */
fun TestSeed.findInvoice(id: Long): InvoiceRecord? = read { repository<InvoiceRecordRepository>().findById(id) }

/** The booking row of invoice [invoiceId], or null (`InvoiceRecordRepository.bookingsFor`). */
fun TestSeed.bookingOf(invoiceId: Long): InvoiceBookingRecord? = read { repository<InvoiceRecordRepository>().bookingsFor(listOf(invoiceId))[invoiceId] }

/** `LegacyDocumentFixtures.createLink`, through `DocumentRecordRepository.createLink`. */
fun TestSeed.createLink(
    documentId: Long,
    bankStatementDocumentId: Long,
    linkedBy: UUID,
    linkedAt: LocalDateTime,
    notes: String? = null,
): DocumentLinkRecord =
    write { repository<DocumentRecordRepository>().createLink(NewDocumentLink(documentId, bankStatementDocumentId, linkedBy, linkedAt, notes)) }

/**
 * A SIGNED Kassenbuch header of [shopId]'s fiscal book linked to document [linkedDocumentId] — a historic entry shape
 * (signed with no TSE run behind it), so a row write; the book itself comes from `CashBookRecordRepository.fiscalBookFor`.
 */
fun TestSeed.signedKassenbuchEntryRow(
    shopId: Long,
    employeeId: UUID,
    linkedDocumentId: Long?,
    belegNr: String,
    belegDatum: String,
    belegtext: String,
    totalAmount: String,
    currentBalance: String,
): Long =
    rows.insert(
        "kassenbuch_header",
        "shop_id" to shopId,
        "cash_book_id" to fiscalBook(shopId).id,
        "employee_id" to employeeId,
        "entry_type" to "CASH_EXPENSE",
        "beleg_nr" to belegNr,
        "beleg_datum" to belegDatum,
        "belegtext" to belegtext,
        "waehrung" to "EUR",
        "total_amount" to BigDecimal(totalAmount),
        "current_balance" to BigDecimal(currentBalance),
        "tse_signing_status" to "SIGNED",
        "linked_document_id" to linkedDocumentId,
        "is_locked" to false,
        "created_at" to currentTimeStamp(),
    )

/** Invoice [id] with its child rows, or null. */
fun TestSeed.loadInvoice(id: Long): LoadedInvoice? =
    read {
        val invoices = repository<InvoiceRecordRepository>()
        invoices.findById(id)?.let { loadedFrom(invoices, it) }
    }

/** The first invoice read from document [documentId] with its child rows, or null. */
fun TestSeed.loadInvoiceBySourceDocument(documentId: Long): LoadedInvoice? =
    read {
        val invoices = repository<InvoiceRecordRepository>()
        invoices.firstBySourceDocument(documentId)?.let { loadedFrom(invoices, it) }
    }

private fun loadedFrom(
    invoices: InvoiceRecordRepository,
    record: InvoiceRecord,
): LoadedInvoice {
    val ids = listOf(record.id)
    return LoadedInvoice(
        record = record,
        lines = invoices.linesFor(ids)[record.id].orEmpty(),
        vatBreakdown = invoices.vatBreakdownFor(ids)[record.id].orEmpty(),
        allowancesCharges = invoices.allowancesChargesFor(ids)[record.id].orEmpty(),
        booking = invoices.bookingsFor(ids)[record.id],
    )
}

/** The document row, or null (`DocumentRecordRepository.findById`). */
fun TestSeed.findDocument(id: Long): DocumentRecord? = read { repository<DocumentRecordRepository>().findById(id) }

/** The first invoice read from document [documentId], or null. */
fun TestSeed.invoiceBySourceDocument(documentId: Long): InvoiceRecord? = read { repository<InvoiceRecordRepository>().firstBySourceDocument(documentId) }

/** Replaces statement [statementId]'s transactions (`BankStatementRecordRepository.replaceTransactions`). */
fun TestSeed.replaceTransactions(
    statementId: Long,
    rows: List<BankTransactionRow>,
) = write { repository<BankStatementRecordRepository>().replaceTransactions(statementId, rows) }

/** Replaces invoice [invoiceId]'s VAT breakdown (`InvoiceRecordRepository.replaceVatBreakdown`). */
fun TestSeed.replaceVatBreakdown(
    invoiceId: Long,
    rows: List<VatBreakdownRow>,
) = write { repository<InvoiceRecordRepository>().replaceVatBreakdown(invoiceId, rows) }

/** Replaces invoice [invoiceId]'s lines (`InvoiceRecordRepository.replaceLines`). */
fun TestSeed.replaceInvoiceLines(
    invoiceId: Long,
    rows: List<InvoiceLineRow>,
) = write { repository<InvoiceRecordRepository>().replaceLines(invoiceId, rows) }

/** Replaces invoice [invoiceId]'s allowances and charges (`InvoiceRecordRepository.replaceAllowancesCharges`). */
fun TestSeed.replaceAllowancesCharges(
    invoiceId: Long,
    rows: List<AllowanceChargeRow>,
) = write { repository<InvoiceRecordRepository>().replaceAllowancesCharges(invoiceId, rows) }

/**
 * Creates or updates invoice [invoiceId]'s booking (`InvoiceRecordRepository.upsertBooking`), with
 * `LegacyDocumentFixtures.upsertInvoiceBooking`'s arguments: a null leaves the field unchanged.
 */
@Suppress("LongParameterList")
fun TestSeed.upsertInvoiceBooking(
    invoiceId: Long,
    accountNo: String? = null,
    bpAccountNo: String? = null,
    buCode: String? = null,
    bookingText: String? = null,
    costCategoryId: String? = null,
    costCategoryId2: String? = null,
    costAmount: BigDecimal? = null,
    typeOfReceivable: String? = null,
    paymentDunningBlock: Boolean? = null,
    paidAt: LocalDateTime? = null,
): InvoiceBookingRecord =
    write {
        repository<InvoiceRecordRepository>().upsertBooking(
            invoiceId,
            InvoiceBookingChange(
                accountNo = accountNo,
                bpAccountNo = bpAccountNo,
                buCode = buCode,
                bookingText = bookingText,
                costCategoryId = costCategoryId,
                costCategoryId2 = costCategoryId2,
                costAmount = costAmount,
                typeOfReceivable = typeOfReceivable,
                paymentDunningBlock = paymentDunningBlock,
                paidAt = paidAt,
            ),
        )
    }

/** An incoming invoice (`InvoiceRecordRepository.create`) with `LegacyDocumentFixtures.createInvoice`'s defaults. */
@Suppress("LongParameterList")
fun TestSeed.invoice(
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
    write {
        repository<InvoiceRecordRepository>().create(
            sourceDocumentId,
            InvoiceHeader(
                eInvoiceFormat = eInvoiceFormat,
                extractionSource = extractionSource,
                invoiceNumber = invoiceNumber,
                issueDate = issueDate,
                dueDate = dueDate,
                deliveryDate = deliveryDate,
                currency = currency,
                invoiceTypeCode = invoiceTypeCode,
                precedingInvoiceReference = precedingInvoiceReference,
                buyerReference = buyerReference,
                sellerName = sellerName,
                sellerVatId = sellerVatId,
                sellerTaxNumber = sellerTaxNumber,
                sellerStreet = sellerStreet,
                sellerZip = sellerZip,
                sellerCity = sellerCity,
                sellerCountry = sellerCountry,
                sellerPhone = sellerPhone,
                sellerEmail = sellerEmail,
                paymentIban = paymentIban,
                paymentReference = paymentReference,
                paymentTermsText = paymentTermsText,
                lineNetTotal = lineNetTotal,
                taxExclusiveTotal = taxExclusiveTotal,
                taxTotal = taxTotal,
                taxInclusiveTotal = taxInclusiveTotal,
                amountDue = amountDue,
            ),
        )
    }
