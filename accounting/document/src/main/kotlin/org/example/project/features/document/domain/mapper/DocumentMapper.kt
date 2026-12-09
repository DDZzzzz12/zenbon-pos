package org.example.project.features.document.domain.mapper

import kotlinx.serialization.json.Json
import org.example.project.core.domain.dto.document.DocumentDto
import org.example.project.core.domain.dto.document.DocumentDto.BankTransactionDto
import org.example.project.core.domain.dto.document.DocumentDto.LineItemDto
import org.example.project.core.domain.dto.document.DocumentDto.TaxLineItemDto
import org.example.project.core.domain.dto.document.DocumentSummaryDto
import org.example.project.core.domain.enums.document.ProcessingStatus
import org.example.project.features.document.domain.models.BankStatementRecord
import org.example.project.features.document.domain.models.BankStatementTransactionRecord
import org.example.project.features.document.domain.models.DocumentRecord
import org.example.project.features.document.domain.models.LegacyBankStatementMetadataRecord
import org.example.project.features.document.domain.models.LegacyInvoiceMetadataRecord
import org.example.project.utils.formatter.toDecimalString
import org.example.project.utils.formatter.toExactDecimalString

/**
 * Converts a document record to its detail DTO.
 *
 * Everything beyond the row comes from [view], loaded for the whole page by `DocumentViewLoader`; this
 * mapper runs no query of its own for the document half:
 * - Invoice metadata from the normalized [DocumentView.invoice], falling back to the frozen legacy
 *   `document_invoice_metadata` row ([DocumentView.legacyInvoice])
 * - Bank statement metadata from the normalized [DocumentView.bankStatement], falling back to the
 *   legacy `document_bank_statement_metadata` row ([DocumentView.legacyStatement])
 * - links, their ends' filenames, the uploader's employee number and the Kassenbuch link
 *
 * `linkCount` is the links touching the document (a self-link counts twice: it is in both directions)
 * plus one for a Kassenbuch link.
 *
 * ### Where the invoice metadata comes from
 * [DocumentView.invoice] is the document's **normalized** invoice. [DocumentView] has no defaults on
 * purpose: a default would let a future call site silently fall back to the frozen legacy row, which is
 * the regression the explicit field exists to close.
 *
 * When a document has both a normalized invoice and a legacy row — every pre-migration document
 * does, via `InvoiceBackfill` — the **normalized** one wins, whole-record. It is the row
 * `PUT /api/invoices/{id}` and `/booking` edit and the row the DATEV Eingangsrechnungen export books
 * from; a detail panel disagreeing with the export is the dangerous direction. Whole-record rather
 * than per-field, so a displayed panel always corresponds to one real invoice instead of being
 * composed out of two sources.
 *
 * The legacy leg survives only as a fallback: `InvoiceBackfill` is best-effort and logs ERROR with
 * the unmapped ids, so on a shop where it failed this is what keeps the panel populated.
 *
 * ### Where the bank-statement metadata comes from
 * [DocumentView.bankStatement] follows exactly the same rule, for the same reason: an uploaded CAMT.053/MT940 is
 * parsed into the normalized model, so a detail panel still reading `document_bank_statement_metadata`
 * would show nothing for every parsed statement. Whole-record again — the normalized statement or the
 * legacy row, never a blend — and no default, so a new call site cannot silently pick legacy. The
 * legacy leg stays live because adminApp's `BankStatementMetadataForm` is still the only manual-entry
 * path and writes there.
 */
fun toDto(
    document: DocumentRecord,
    view: DocumentView,
): DocumentDto.DocumentResponseDto {
    val invoice = view.invoice

    // Map type-specific metadata, whole-record: the normalized row or the legacy one, never a blend
    val invoiceMetadataDto =
        if (document.isInvoice()) {
            invoice?.toMetadataDto() ?: view.legacyInvoice?.toDto()
        } else {
            null
        }

    val bankStatementMetadataDto =
        if (document.isBankStatement()) {
            view.bankStatement?.toMetadataDto() ?: view.legacyStatement?.toDto()
        } else {
            null
        }

    val linkedBankStatements =
        view.links
            .filter { it.bankStatementDocumentId != document.id }
            .map { link ->
                DocumentDto.LinkedBankStatementSummary(
                    documentId = link.bankStatementDocumentId,
                    filename = view.linkedFilenames.getValue(link.bankStatementDocumentId),
                )
            }.distinctBy { it.documentId }

    val linkedDocuments =
        view.links
            .filter { it.documentId != document.id }
            .map { link ->
                DocumentDto.LinkedDocumentSummary(
                    documentId = link.documentId,
                    filename = view.linkedFilenames.getValue(link.documentId),
                )
            }.distinctBy { it.documentId }

    return DocumentDto.DocumentResponseDto(
        id = document.id,
        filename = document.filename,
        fileType = document.fileType,
        fileSize = document.fileSize,
        uploadedAt = document.uploadedAt.toString(),
        updatedAt = document.updatedAt?.toString(),
        uploadedBy = view.uploaderNumber,
        downloadUrl = documentFileUrl(document.id),
        formattedFileSize = document.formatFileSize(),
        monthFolder = document.getMonthFolder(),
        mediaType = document.mediaType,
        processingStatus = ProcessingStatus.valueOf(document.processingStatus),
        invoiceMetadata = invoiceMetadataDto,
        bankStatementMetadata = bankStatementMetadataDto,
        invoiceId = invoice?.invoice?.id,
        invoiceStorno = invoice?.storno?.toDto(),
        linkCount = view.linkCount(),
        allocationCount = view.allocationCount,
        linkedBankStatements = linkedBankStatements,
        linkedDocuments = linkedDocuments,
        linkedKassenbuch = view.kassenbuch,
        isActive = document.isActive,
    )
}

/** Links touching the document (a self-link counts twice) plus one for a Kassenbuch link. */
private fun DocumentView.linkCount(): Int = links.size + if (kassenbuch != null) 1 else 0

/** Ids of the bank statements the document is linked to, other than itself. */
private fun DocumentView.linkedBankStatementIds(documentId: Long): List<Long> =
    links.filter { it.bankStatementDocumentId != documentId }.map { it.bankStatementDocumentId }

/** Ids of the documents linked to this one as a statement, other than itself. */
private fun DocumentView.linkedDocumentIds(documentId: Long): List<Long> = links.filter { it.documentId != documentId }.map { it.documentId }

/**
 * Converts a frozen legacy `document_invoice_metadata` row to its DTO (the fallback leg only).
 */
fun LegacyInvoiceMetadataRecord.toDto(): DocumentDto.InvoiceMetadataDto {
    val json = Json { ignoreUnknownKeys = true }

    val taxLineItems =
        taxLineItemsJson?.let { raw ->
            try {
                json.decodeFromString<List<TaxLineItemDto>>(raw)
            } catch (_: Exception) {
                null
            }
        }
    val lineItems =
        lineItemsJson?.let { raw ->
            try {
                json.decodeFromString<List<LineItemDto>>(raw)
            } catch (_: Exception) {
                null
            }
        }

    return DocumentDto.InvoiceMetadataDto(
        vendorName = vendorName,
        invoiceNumber = invoiceNumber,
        invoiceDate = invoiceDate?.toString(),
        dueDate = dueDate?.toString(),
        netAmount = netAmount?.toDecimalString(),
        grossAmount = grossAmount?.toDecimalString(),
        taxAmount = taxAmount?.toDecimalString(),
        taxRate = taxRate?.toDecimalString(),
        currency = currency,
        iban = iban,
        paymentReference = paymentReference,
        supplierCity = supplierCity,
        vatId = vatId,
        accountNo = accountNo,
        bpAccountNo = bpAccountNo,
        deliveryDate = deliveryDate?.toString(),
        bookingText = bookingText,
        taxLineItems = taxLineItems,
        lineItems = lineItems,
        invoiceType = invoiceType,
        draweeNo = draweeNo,
        supplierStreet = supplierStreet,
        supplierZip = supplierZip,
        supplierCountry = supplierCountry,
        supplierPhone = supplierPhone,
        supplierEmail = supplierEmail,
        paymentConditionsText = paymentConditionsText,
        paidAt = paidAt?.toString(),
        paymentDunningBlock = paymentDunningBlock,
        costCategoryId = costCategoryId,
        costCategoryId2 = costCategoryId2,
        costAmount = costAmount?.toDecimalString(),
        buCode = buCode,
        typeOfReceivable = typeOfReceivable,
    )
}

/**
 * Converts a legacy `document_bank_statement_metadata` row to its DTO (the fallback leg only).
 *
 * The legacy `transactions_json` blob is decoded into its own four-field [BankTransactionDto] shape
 * and then widened to the normalized [DocumentDto.BankStatementTransactionDto] the DTO now carries —
 * see [BankTransactionDto.toBankStatementTransactionDto].
 */
fun LegacyBankStatementMetadataRecord.toDto(): DocumentDto.BankStatementMetadataDto {
    val json = Json { ignoreUnknownKeys = true }

    val transactions =
        transactionsJson?.let { raw ->
            try {
                json.decodeFromString<List<BankTransactionDto>>(raw).map {
                    it.toBankStatementTransactionDto(currency)
                }
            } catch (_: Exception) {
                null
            }
        }

    return DocumentDto.BankStatementMetadataDto(
        bankName = bankName,
        bic = bic,
        iban = iban,
        accountNumber = accountNumber,
        statementNumber = statementNumber,
        statementDate = statementDate?.toString(),
        periodStart = periodStart?.toString(),
        periodEnd = periodEnd?.toString(),
        openingBalance = openingBalance?.toDecimalString(),
        closingBalance = closingBalance?.toDecimalString(),
        currency = currency,
        transactions = transactions,
    )
}

/**
 * Widens a legacy `transactions_json` entry into the normalized transaction DTO.
 *
 * The legacy shape has one date, a free-text description, a possibly signed amount and a free-text
 * `type`; everything the normalized model records beyond that (counterparty, remittance reference,
 * mandate, `BkTxCd` classification) is null, because the blob never held it.
 *
 * Two deliberate derivations, so the widened row still honours the DTO's contract:
 * - [DocumentDto.BankStatementTransactionDto.amount] is documented as always positive with the
 *   direction in `creditDebit`, so a signed legacy amount is split into its magnitude and a
 *   `"DBIT"`/`"CRDT"` direction. An amount that does not parse as a decimal passes through verbatim
 *   rather than being dropped.
 * - `creditDebit` prefers the legacy `type` when it already reads `CRDT`/`DBIT`, and otherwise comes
 *   from the sign. Any other `type` value is free text from an extractor that no longer exists and
 *   is not carried: guessing a direction out of it would be inventing one.
 *
 * [statementCurrency] is the statement's own currency — the legacy blob has no per-line currency and
 * `document_bank_statement_metadata.currency` is NOT NULL.
 */
private fun BankTransactionDto.toBankStatementTransactionDto(statementCurrency: String): DocumentDto.BankStatementTransactionDto {
    val parsedAmount = amount?.toBigDecimalOrNull()

    return DocumentDto.BankStatementTransactionDto(
        bookingDate = date,
        valueDate = date,
        amount = parsedAmount?.abs()?.toExactDecimalString() ?: amount,
        currency = statementCurrency,
        creditDebit = legacyCreditDebit(parsedAmount?.signum()),
        remittanceUnstructured = description.takeIf { it.isNotBlank() },
    )
}

/** `type` when it is already an ISO 20022 direction, else the amount's sign, else unknown. */
private fun BankTransactionDto.legacyCreditDebit(amountSignum: Int?): String? {
    val declared = type?.trim()?.uppercase()
    if (declared == "CRDT" || declared == "DBIT") return declared

    return when {
        amountSignum == null -> null
        amountSignum < 0 -> "DBIT"
        else -> "CRDT"
    }
}

/**
 * The path that serves a document's file: `GET /api/documents/{id}/file` in `DocumentRoutes`.
 *
 * Both DTOs used to hard-code `/api/v1/pdfs/{id}/file`, a path no route serves: following it was
 * refused with a 403 by the authorization plugin, which has no rule for it (E2E-2026-09-20
 * round 2, R2-2). Change this together with the route.
 */
fun documentFileUrl(documentId: Long): String = "/api/documents/$documentId/file"

fun DocumentRecord.toSummaryDto(): DocumentSummaryDto =
    DocumentSummaryDto(
        id = this.id,
        filename = this.filename,
        downloadUrl = documentFileUrl(this.id),
    )

/**
 * Converts a document record to the lightweight list item DTO.
 * Used for document list display — only flattened fields needed for list items.
 *
 * ### Where the invoice columns come from
 * [DocumentView.invoice] is the document's **normalized** invoice. `DocumentViewLoader` resolves a whole
 * page with one `InvoiceRecordRepository.firstBySourceDocuments` query and one `InvoiceAggregateLoader`
 * batch rather than a lazy per-row referrer, which would be an N+1 on an endpoint that returns up to 100
 * rows; the same loader batches the links, legacy rows, uploader numbers and Kassenbuch links. [DocumentView] has no defaults, so a
 * future call site cannot silently fall back to the frozen legacy row.
 *
 * When a document has both a normalized invoice and a legacy `document_invoice_metadata` row — every
 * pre-migration document does, via `InvoiceBackfill` — the **normalized** one wins, and wins for all
 * six columns together. It is the row `PUT /api/invoices/{id}` edits and the row the DATEV
 * Eingangsrechnungen export books from; a list disagreeing with the export is the dangerous
 * direction. Whole-record rather than per-field, so a displayed row always corresponds to one real
 * invoice instead of being composed out of two sources.
 *
 * The legacy leg survives only as a fallback: `InvoiceBackfill` is best-effort and logs ERROR with
 * the unmapped ids, so on a shop where it failed this is what keeps the list populated.
 *
 * The **bank-statement** columns follow the same rule, and for the same reason. Uploaded CAMT.053 and
 * MT940 statements are parsed into the normalized model by `ParsedStatementWriter`, so
 * [DocumentView.bankStatement] — batched by `BankStatementRecordRepository.firstBySourceDocuments`, not a per-row referrer — wins
 * whole-record. `document_bank_statement_metadata` remains the fallback because adminApp's
 * `BankStatementMetadataForm` is still the only manual-entry path and writes there; a hand-entered
 * statement has no normalized row at all.
 */
fun DocumentRecord.toListItemDto(view: DocumentView): DocumentDto.DocumentListItemDto {
    val invoice = view.invoice
    val bank = view.bankStatement?.statement?.toListColumns() ?: view.legacyStatement?.toListColumns() ?: BankStatementListColumns()
    val invoiceColumns = invoice?.invoice?.toListColumns() ?: view.legacyInvoice?.toListColumns() ?: InvoiceListColumns()

    return DocumentDto.DocumentListItemDto(
        id = id,
        filename = filename,
        fileType = fileType,
        processingStatus = ProcessingStatus.valueOf(processingStatus),
        isActive = isActive,
        linkCount = view.linkCount(),
        allocationCount = view.allocationCount,
        hasInvoice = invoice != null,
        amount = invoiceColumns.amount,
        date = invoiceColumns.date ?: bank.statementDate,
        reference = invoiceColumns.reference,
        vendorName = invoiceColumns.vendorName,
        iban = invoiceColumns.iban,
        currency = invoiceColumns.currency,
        statementDate = bank.statementDate,
        closingBalance = bank.closingBalance,
        bankName = bank.bankName,
        linkedKassenbuchIds = view.kassenbuch?.let { listOf(it.headerId) } ?: emptyList(),
        linkedBankStatementIds = view.linkedBankStatementIds(id),
        linkedDocumentIds = view.linkedDocumentIds(id),
        uploadedBy = view.uploaderNumber,
        uploadedAt = uploadedAt.toString(),
    )
}

/**
 * The six invoice columns a document list row shows, in wire form.
 *
 * A carrier rather than six coalescing expressions, so the choice between the normalized invoice and
 * the frozen legacy row is made **once** for the whole row — see [toListItemDto].
 */
internal data class InvoiceListColumns(
    val amount: String? = null,
    val date: String? = null,
    val reference: String? = null,
    val vendorName: String? = null,
    val iban: String? = null,
    val currency: String? = null,
)

/**
 * The three bank-statement columns a document list row shows, in wire form.
 *
 * Same carrier trick as [InvoiceListColumns]: the choice between the normalized statement and the
 * legacy row is made **once** for the whole row — see [toListItemDto].
 */
private data class BankStatementListColumns(
    val statementDate: String? = null,
    val closingBalance: String? = null,
    val bankName: String? = null,
)

/** Normalized statement → list columns (the header only). */
private fun BankStatementRecord.toListColumns(): BankStatementListColumns =
    BankStatementListColumns(
        statementDate = statementDate?.toString(),
        closingBalance = closingBalance?.toDecimalString(),
        bankName = bankName,
    )

/** Legacy metadata → list columns; the fallback leg only. */
private fun LegacyBankStatementMetadataRecord.toListColumns(): BankStatementListColumns =
    BankStatementListColumns(
        statementDate = statementDate?.toString(),
        closingBalance = closingBalance?.toDecimalString(),
        bankName = bankName,
    )

/** Legacy metadata → list columns; the fallback leg only. Mirrors `LegacyInvoiceSync.writeHeader`. */
private fun LegacyInvoiceMetadataRecord.toListColumns(): InvoiceListColumns =
    InvoiceListColumns(
        amount = grossAmount?.toDecimalString(),
        date = invoiceDate?.toString(),
        reference = invoiceNumber,
        vendorName = vendorName,
        iban = iban,
        currency = currency,
    )

/**
 * Converts a document record to the metadata DTO (no file bytes).
 * Used for GET /documents/{id}/metadata — full metadata without file content.
 *
 * [DocumentView.invoice] follows the same rule as [toDto]'s: the normalized invoice wins whole-record,
 * the frozen legacy row is the fallback, and [DocumentView] has no defaults so a new call site cannot
 * silently pick legacy. [DocumentView.bankStatement] behaves identically for the statement panel.
 */
fun DocumentRecord.toMetadataDto(view: DocumentView): DocumentDto.DocumentMetadataDto {
    val invDto = if (isInvoice()) view.invoice?.toMetadataDto() ?: view.legacyInvoice?.toDto() else null
    val bankDto = if (isBankStatement()) view.bankStatement?.toMetadataDto() ?: view.legacyStatement?.toDto() else null

    return DocumentDto.DocumentMetadataDto(
        id = id,
        filename = filename,
        fileType = fileType,
        processingStatus = ProcessingStatus.valueOf(processingStatus),
        isActive = isActive,
        linkCount = view.linkCount(),
        invoiceMetadata = invDto,
        bankStatementMetadata = bankDto,
        linkedKassenbuchIds = view.kassenbuch?.let { listOf(it.headerId) } ?: emptyList(),
        linkedBankStatementIds = view.linkedBankStatementIds(id),
        linkedDocumentIds = view.linkedDocumentIds(id),
        uploadedBy = view.uploaderNumber,
        uploadedAt = uploadedAt.toString(),
    )
}

// ===== NORMALIZED BANK STATEMENT MAPPERS (the invoice mappers are in InvoiceMapper.kt, on records) =====

/*
 * Money formatting rule for the normalized model:
 * - Document-level totals (invoice totals, statement balances) and the booking `costAmount` are
 *   read as money, so they render at scale 2 via [toDecimalString].
 * - Line-level values (unit price, quantity, line net amount, VAT breakdown amounts, transaction
 *   amount) render with their stored scale via [toExactDecimalString]. Pinning scale 2 here would
 *   round a four-decimal BT-146 unit price and silently defeat the DECIMAL(19,4) columns.
 * Rates (`vatRate`) are not money; they render exactly, preserving the stored DECIMAL(5,2).
 */

/**
 * Normalized statement → the legacy-shaped [DocumentDto.BankStatementMetadataDto] the document detail
 * endpoints and both clients still consume. Reads no database; the entries must have been loaded.
 *
 * The inverse of `DocumentBankStatementMetadata.toDto()`, field for field, so repointing the detail
 * panel at the normalized model changes what is rendered but not how. Balances are document-level
 * money and render at scale 2 via [toDecimalString].
 *
 * Two normalized columns have no legacy counterpart and are therefore not carried: `format`
 * (`camt053`/`mt940`/…) and `legalSequenceNumber`. No response carries them today.
 */
fun BankStatementAggregate.toMetadataDto(): DocumentDto.BankStatementMetadataDto =
    DocumentDto.BankStatementMetadataDto(
        bankName = statement.bankName,
        bic = statement.accountBic,
        iban = statement.accountIban,
        accountNumber = statement.accountNumber,
        statementNumber = statement.statementNumber,
        statementDate = statement.statementDate?.toString(),
        periodStart = statement.periodStart?.toString(),
        periodEnd = statement.periodEnd?.toString(),
        openingBalance = statement.openingBalance?.toDecimalString(),
        closingBalance = statement.closingBalance?.toDecimalString(),
        currency = statement.currency,
        transactions = loadedTransactions().map { it.toDto() },
    )

/** The entries in id order; refuses an aggregate whose entries the view did not load. */
private fun BankStatementAggregate.loadedTransactions(): List<BankStatementTransactionRecord> =
    checkNotNull(transactions) { "statement entries not loaded for this view" }

/**
 * Converts a [BankStatementTransactionRecord] to its DTO.
 *
 * `rawEntry` is deliberately not carried: it is an escape hatch for unmodelled CAMT fields that no
 * business logic reads, and the DTO has no field for it. The amount renders at its stored scale 4.
 */
fun BankStatementTransactionRecord.toDto(): DocumentDto.BankStatementTransactionDto =
    DocumentDto.BankStatementTransactionDto(
        bookingDate = bookingDate.toString(),
        valueDate = valueDate.toString(),
        amount = amount.toExactDecimalString(),
        currency = currency,
        creditDebit = creditDebit,
        counterpartyName = counterpartyName,
        counterpartyIban = counterpartyIban,
        counterpartyBic = counterpartyBic,
        endToEndId = endToEndId,
        mandateId = mandateId,
        creditorId = creditorId,
        remittanceUnstructured = remittanceUnstructured,
        remittanceStructuredRef = remittanceStructuredRef,
        status = status,
        bankTxDomain = bankTxDomain,
        bankTxFamily = bankTxFamily,
        bankTxSubFamily = bankTxSubFamily,
        accountServicerReference = accountServicerReference,
        reversalIndicator = reversalIndicator,
        duplicateOfTransactionId = duplicateOfTransactionId,
    )
