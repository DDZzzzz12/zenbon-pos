package org.example.project.features.document.data.repository

import kotlinx.datetime.LocalDateTime
import org.example.project.accounting.db.AccountingDatabases
import org.example.project.core.domain.enums.document.ProcessingStatus
import org.example.project.db.DatabaseEngine
import org.example.project.db.UniqueKey
import org.example.project.features.document.domain.models.BankStatementMetadataValues
import org.example.project.features.document.domain.models.DocumentLinkRecord
import org.example.project.features.document.domain.models.DocumentRecord
import org.example.project.features.document.domain.models.DocumentStorageStatistics
import org.example.project.features.document.domain.models.LegacyBankStatementMetadataRecord
import org.example.project.features.document.domain.models.LegacyInvoiceMetadataRecord
import org.example.project.features.document.domain.models.NewDocument
import org.example.project.features.document.domain.models.NewDocumentLink
import org.example.project.features.document.domain.models.UnlinkedCandidate
import org.example.project.features.document.domain.repository.DocumentRecordRepository
import org.example.project.features.document.domain.repository.DocumentSearchFilter
import org.example.project.features.document.domain.repository.UnlinkedDocumentFilter
import org.example.project.money.Decimal
import java.math.BigDecimal
import kotlin.uuid.ExperimentalUuidApi
import kotlin.uuid.Uuid
import kotlin.uuid.toJavaUuid
import kotlin.uuid.toKotlinUuid

/**
 * The unique key behind [DocumentRecordRepository.createLink]'s duplicate refusal: two requests linking the
 * same pair concurrently can only make the second insert hit it.
 */
val DOCUMENT_LINK_PAIR_KEY =
    UniqueKey(
        "document_links",
        listOf("document_id", "bank_statement_document_id"),
        "document_links_document_id_bank_statement_document_id_unique",
    )

/**
 * [DocumentRecordRepository] on any [DatabaseEngine] (SQLite or PostgreSQL). Never opens a transaction.
 * `updated_at` is stamped from [clock]; inserts read the stored row back.
 *
 * Money crosses into the records as [BigDecimal] at the column scale (the adapters decode at it) and is
 * written as [Decimal], which the adapter rounds HALF_UP to the column scale. `IN` lists are chunked at
 * [IN_LIST_CHUNK] ids.
 */
@OptIn(ExperimentalUuidApi::class)
class DocumentRecordRepositoryImpl(
    private val engine: DatabaseEngine,
    private val clock: () -> LocalDateTime,
) : DocumentRecordRepository {
    private val db = AccountingDatabases.create(engine.driver)
    private val documents = db.documentQueries
    private val links = db.documentLinkQueries
    private val legacy = db.documentLegacyMetadataQueries
    private val search = db.documentSearchQueries

    /** The uploader is checked first so a missing one is today's 400, not a foreign-key failure. */
    override fun create(document: NewDocument): DocumentRecord {
        val uploader = document.uploadedBy.toKotlinUuid()
        requireNotNull(documents.selectEmployeeExists(uploader).executeAsOneOrNull()) { "Employee not found: ${document.uploadedBy}" }
        documents.insertDocument(
            filename = document.filename,
            fileType = document.fileType,
            filePath = document.filePath,
            fileSize = document.fileSize,
            uploadedAt = document.uploadedAt,
            uploadedBy = uploader,
            metadataJson = document.metadataJson,
            contentHash = document.contentHash,
            ocrText = document.ocrText,
            mediaType = document.mediaType,
        )
        return checkNotNull(findById(engine.sql.lastInsertId())) { "Inserted document not found" }
    }

    override fun findById(id: Long): DocumentRecord? = documents.selectById(id, ::toDocumentRecord).executeAsOneOrNull()

    override fun findByIds(ids: Collection<Long>): Map<Long, DocumentRecord> =
        chunked(ids)
            .flatMap { chunk -> documents.selectByIds(chunk, ::toDocumentRecord).executeAsList() }
            .associateBy { it.id }

    override fun exists(id: Long): Boolean = documents.selectIdExists(id).executeAsOneOrNull() != null

    override fun existsActiveWithContentHash(contentHash: String): Boolean = documents.selectActiveIdByContentHash(contentHash).executeAsOneOrNull() != null

    override fun setActive(
        id: Long,
        active: Boolean,
    ): Boolean = documents.setActive(active = active, updatedAt = clock(), id = id).value > 0L

    override fun updateMetadataJson(
        id: Long,
        metadataJson: String,
    ): Boolean = documents.updateMetadataJson(metadataJson = metadataJson, updatedAt = clock(), id = id).value > 0L

    override fun updateProcessingStatus(
        id: Long,
        status: ProcessingStatus,
    ): Boolean = documents.updateProcessingStatus(processingStatus = status.name, updatedAt = clock(), id = id).value > 0L

    override fun storageStatistics(): DocumentStorageStatistics =
        DocumentStorageStatistics(
            totalDocuments = documents.countActive().executeAsOne(),
            invoiceCount = documents.countActiveByType("INVOICE").executeAsOne(),
            bankStatementCount = documents.countActiveByType("BANK_STATEMENT").executeAsOne(),
            contractsCount = documents.countActiveByType("CONTRACTS").executeAsOne(),
            customCount = documents.countActiveNotInTypes(STANDARD_TYPES).executeAsOne(),
            totalStorageBytes = documents.sumActiveFileSize().executeAsOne(),
        )

    override fun search(
        filter: DocumentSearchFilter,
        offset: Int,
        limit: Int,
    ): List<DocumentRecord> {
        val b = bindings(filter)
        return search
            .searchDocuments(
                anyActivity = b.anyActivity,
                fileType = b.fileType,
                anyStatus = b.anyStatus,
                statuses = b.statuses,
                lowerBound = b.lowerBound,
                toDate = b.toDate,
                monthEnd = b.monthEnd,
                uploadedBy = b.uploadedBy,
                searchPattern = b.searchPattern,
                vendorPattern = b.vendorPattern,
                invoiceNumber = b.invoiceNumber,
                minAmount = b.minAmount,
                maxAmount = b.maxAmount,
                bankPattern = b.bankPattern,
                statementNumber = b.statementNumber,
                limit = limit.toLong(),
                offset = offset.toLong(),
                mapper = ::toDocumentRecord,
            ).executeAsList()
    }

    override fun count(filter: DocumentSearchFilter): Long {
        val b = bindings(filter)
        return search
            .countDocuments(
                anyActivity = b.anyActivity,
                fileType = b.fileType,
                anyStatus = b.anyStatus,
                statuses = b.statuses,
                lowerBound = b.lowerBound,
                toDate = b.toDate,
                monthEnd = b.monthEnd,
                uploadedBy = b.uploadedBy,
                searchPattern = b.searchPattern,
                vendorPattern = b.vendorPattern,
                invoiceNumber = b.invoiceNumber,
                minAmount = b.minAmount,
                maxAmount = b.maxAmount,
                bankPattern = b.bankPattern,
                statementNumber = b.statementNumber,
            ).executeAsOne()
    }

    override fun unlinkedCandidates(filter: UnlinkedDocumentFilter): List<UnlinkedCandidate> =
        search
            .selectUnlinkedCandidates(
                fileType = filter.fileType,
                noExclusions = flag(filter.excludeTypes.isEmpty()),
                excludeTypes = filter.excludeTypes.ifEmpty { PLACEHOLDER_LIST },
                searchPattern = pattern(filter.search),
                fromDate = filter.from,
                toDate = filter.to,
                keepLinked = flag(filter.skipLinkFilter),
            ) { id, uploadedAt -> UnlinkedCandidate(id, uploadedAt) }
            .executeAsList()

    /**
     * Every search parameter, built once for both [search] and [count] so the two cannot drift. Blank
     * `searchTerm`, `vendorName`, `invoiceNumber`, `bankName` and `statementNumber` are off; a blank `fileType`
     * is not. Null or empty statuses are off. The month (`YYYY-MM`, ignored when unparsable) becomes
     * `[first day, next month's first day)`, and its start merges with `fromDate` into the later lower bound.
     */
    private fun bindings(filter: DocumentSearchFilter): SearchBindings {
        val month = filter.month?.let(::monthRange)
        val statuses = filter.processingStatuses.orEmpty().map { it.name }
        return SearchBindings(
            anyActivity = flag(!filter.activeOnly),
            fileType = filter.fileType,
            anyStatus = flag(statuses.isEmpty()),
            statuses = statuses.ifEmpty { PLACEHOLDER_LIST },
            lowerBound = listOfNotNull(filter.fromDate, month?.first).maxOrNull(),
            toDate = filter.toDate,
            monthEnd = month?.second,
            uploadedBy = filter.uploadedBy?.toString(),
            searchPattern = pattern(filter.searchTerm),
            vendorPattern = pattern(filter.vendorName),
            invoiceNumber = filter.invoiceNumber?.takeUnless { it.isBlank() },
            minAmount = filter.minAmount?.toDouble(),
            maxAmount = filter.maxAmount?.toDouble(),
            bankPattern = pattern(filter.bankName),
            statementNumber = filter.statementNumber?.takeUnless { it.isBlank() },
        )
    }

    /** `[first of month, first of next month)` for `YYYY-MM`; null when unparsable (the filter is then off). */
    private fun monthRange(month: String): Pair<LocalDateTime, LocalDateTime>? {
        val parts = month.split("-")
        if (parts.size != 2) return null
        val year = parts[0].toIntOrNull() ?: return null
        val monthNumber = parts[1].toIntOrNull() ?: return null
        val start = LocalDateTime(year, monthNumber, 1, 0, 0)
        val end = if (monthNumber == DECEMBER) LocalDateTime(year + 1, 1, 1, 0, 0) else LocalDateTime(year, monthNumber + 1, 1, 0, 0)
        return start to end
    }

    /** A case-insensitive substring pattern; null (off) for a null or blank term. */
    private fun pattern(term: String?): String? = term?.takeUnless { it.isBlank() }?.let { "%${it.lowercase()}%" }

    /** The queries' on/off switch: 1 = the filter is off. */
    private fun flag(off: Boolean): Long = if (off) 1L else 0L

    /** Today's order of checks: the document, the statement, its type, then the duplicate. */
    override fun createLink(link: NewDocumentLink): DocumentLinkRecord {
        if (!exists(link.documentId)) throw NoSuchElementException("Document not found: ${link.documentId}")
        val statement =
            findById(link.bankStatementDocumentId)
                ?: throw NoSuchElementException("Document not found: ${link.bankStatementDocumentId}")
        require(statement.isBankStatement()) { "Document must be of type BANK_STATEMENT" }
        check(links.countLink(link.documentId, link.bankStatementDocumentId).executeAsOne() == 0L) {
            "Link already exists between these documents"
        }
        links.insertLink(
            documentId = link.documentId,
            bankStatementDocumentId = link.bankStatementDocumentId,
            linkedBy = link.linkedBy.toString(),
            linkedAt = link.linkedAt,
            notes = link.notes,
        )
        return checkNotNull(links.selectLinkById(engine.sql.lastInsertId(), ::toLinkRecord).executeAsOneOrNull()) {
            "Inserted document link not found"
        }
    }

    override fun linksOf(documentId: Long): List<DocumentLinkRecord> = linksTouching(listOf(documentId))[documentId].orEmpty()

    /**
     * Two reads per chunk (as document, as statement), each by link id; per document the as-document links
     * come first. A self-link is in both reads, so it appears twice.
     */
    override fun linksTouching(documentIds: Collection<Long>): Map<Long, List<DocumentLinkRecord>> {
        val asDocument = mutableMapOf<Long, MutableList<DocumentLinkRecord>>()
        val asStatement = mutableMapOf<Long, MutableList<DocumentLinkRecord>>()
        chunked(documentIds).forEach { chunk ->
            links.selectLinksByDocumentIds(chunk, ::toLinkRecord).executeAsList().forEach {
                asDocument.getOrPut(it.documentId) { mutableListOf() }.add(it)
            }
            links.selectLinksByStatementIds(chunk, ::toLinkRecord).executeAsList().forEach {
                asStatement.getOrPut(it.bankStatementDocumentId) { mutableListOf() }.add(it)
            }
        }
        return (asDocument.keys + asStatement.keys).associateWith { id ->
            asDocument[id].orEmpty() + asStatement[id].orEmpty()
        }
    }

    override fun deleteLink(linkId: Long): Boolean = links.deleteLink(linkId).value > 0L

    override fun legacyInvoiceMetadataFor(documentIds: Collection<Long>): Map<Long, LegacyInvoiceMetadataRecord> =
        chunked(documentIds)
            .flatMap { chunk -> legacy.selectLegacyInvoiceMetadataByDocumentIds(chunk, ::toLegacyInvoiceRecord).executeAsList() }
            .associateBy { it.documentId }

    override fun allLegacyInvoiceMetadata(): List<LegacyInvoiceMetadataRecord> = legacy.selectAllLegacyInvoiceMetadata(::toLegacyInvoiceRecord).executeAsList()

    override fun legacyBankStatementMetadataFor(documentIds: Collection<Long>): Map<Long, LegacyBankStatementMetadataRecord> =
        chunked(documentIds)
            .flatMap { chunk -> legacy.selectLegacyBankMetadataByDocumentIds(chunk, ::toLegacyBankRecord).executeAsList() }
            .associateBy { it.documentId }

    override fun createBankStatementMetadata(
        documentId: Long,
        values: BankStatementMetadataValues,
    ): LegacyBankStatementMetadataRecord {
        if (!exists(documentId)) throw NoSuchElementException("Document not found: $documentId")
        check(legacy.countLegacyBankMetadata(documentId).executeAsOne() == 0L) {
            "Bank statement metadata already exists for document: $documentId"
        }
        insertBankMetadata(documentId, values)
        return legacyBankStatementMetadataFor(listOf(documentId)).getValue(documentId)
    }

    /**
     * Stamps the document first (its zero-row result is the missing-document refusal), then updates the row
     * and, when there is none, inserts it. The unique `pdf_document_id` backs the check-then-insert.
     */
    override fun saveBankStatementMetadata(
        documentId: Long,
        values: BankStatementMetadataValues,
    ) {
        if (documents.touchUpdatedAt(clock(), documentId).value == 0L) throw NoSuchElementException("Document not found: $documentId")
        val updated =
            legacy.updateLegacyBankMetadata(
                bankName = values.bankName,
                bic = values.bic,
                iban = values.iban,
                accountNumber = values.accountNumber,
                statementNumber = values.statementNumber,
                statementDate = values.statementDate,
                periodStart = values.periodStart,
                periodEnd = values.periodEnd,
                openingBalance = toMoney(values.openingBalance),
                closingBalance = toMoney(values.closingBalance),
                currency = values.currency,
                transactionsJson = values.transactionsJson,
                documentId = documentId,
            )
        if (updated.value == 0L) insertBankMetadata(documentId, values)
    }

    private fun insertBankMetadata(
        documentId: Long,
        values: BankStatementMetadataValues,
    ) {
        legacy.insertLegacyBankMetadata(
            documentId = documentId,
            bankName = values.bankName,
            bic = values.bic,
            iban = values.iban,
            accountNumber = values.accountNumber,
            statementNumber = values.statementNumber,
            statementDate = values.statementDate,
            periodStart = values.periodStart,
            periodEnd = values.periodEnd,
            openingBalance = toMoney(values.openingBalance),
            closingBalance = toMoney(values.closingBalance),
            currency = values.currency ?: DEFAULT_CURRENCY,
            transactionsJson = values.transactionsJson,
        )
    }

    private fun chunked(ids: Collection<Long>): List<List<Long>> = ids.distinct().chunked(IN_LIST_CHUNK)

    @Suppress("LongParameterList")
    private fun toDocumentRecord(
        id: Long,
        filename: String,
        fileType: String,
        filePath: String,
        fileSize: Long,
        uploadedAt: LocalDateTime,
        updatedAt: LocalDateTime?,
        uploadedBy: Uuid,
        metadataJson: String?,
        isActive: Boolean,
        contentHash: String,
        ocrText: String?,
        mediaType: String,
        processingStatus: String,
        processingRetryCount: Long,
        processingError: String?,
        processingStartedAt: Long?,
    ) = DocumentRecord(
        id = id,
        filename = filename,
        fileType = fileType,
        filePath = filePath,
        fileSize = fileSize,
        uploadedAt = uploadedAt,
        updatedAt = updatedAt,
        uploadedBy = uploadedBy.toJavaUuid(),
        metadataJson = metadataJson,
        isActive = isActive,
        contentHash = contentHash,
        ocrText = ocrText,
        mediaType = mediaType,
        processingStatus = processingStatus,
        processingRetryCount = processingRetryCount.toInt(),
        processingError = processingError,
        processingStartedAt = processingStartedAt,
    )

    @Suppress("LongParameterList")
    private fun toLinkRecord(
        id: Long,
        documentId: Long,
        bankStatementDocumentId: Long,
        linkedBy: String,
        linkedAt: LocalDateTime,
        notes: String?,
    ) = DocumentLinkRecord(id, documentId, bankStatementDocumentId, linkedBy, linkedAt, notes)

    @Suppress("LongParameterList")
    private fun toLegacyBankRecord(
        id: Long,
        documentId: Long,
        bankName: String?,
        bic: String?,
        iban: String?,
        accountNumber: String?,
        statementNumber: String?,
        statementDate: LocalDateTime?,
        periodStart: LocalDateTime?,
        periodEnd: LocalDateTime?,
        openingBalance: Decimal?,
        closingBalance: Decimal?,
        currency: String,
        transactionsJson: String?,
    ) = LegacyBankStatementMetadataRecord(
        id = id,
        documentId = documentId,
        bankName = bankName,
        bic = bic,
        iban = iban,
        accountNumber = accountNumber,
        statementNumber = statementNumber,
        statementDate = statementDate,
        periodStart = periodStart,
        periodEnd = periodEnd,
        openingBalance = openingBalance?.let(::toDecimal),
        closingBalance = closingBalance?.let(::toDecimal),
        currency = currency,
        transactionsJson = transactionsJson,
    )

    @Suppress("LongParameterList", "LongMethod")
    private fun toLegacyInvoiceRecord(
        id: Long,
        documentId: Long,
        vendorName: String?,
        invoiceNumber: String?,
        invoiceDate: LocalDateTime?,
        dueDate: LocalDateTime?,
        netAmount: Decimal?,
        grossAmount: Decimal?,
        taxAmount: Decimal?,
        taxRate: Decimal?,
        currency: String,
        iban: String?,
        paymentReference: String?,
        supplierCity: String?,
        vatId: String?,
        accountNo: String?,
        bpAccountNo: String?,
        deliveryDate: LocalDateTime?,
        bookingText: String?,
        taxLineItemsJson: String?,
        lineItemsJson: String?,
        paymentDetailsJson: String?,
        discountTermsJson: String?,
        invoiceType: String?,
        draweeNo: String?,
        orderId: String?,
        supplierStreet: String?,
        supplierZip: String?,
        supplierCountry: String?,
        supplierPhone: String?,
        supplierEmail: String?,
        shipToCountry: String?,
        shipFromCountry: String?,
        paymentConditionsText: String?,
        paidAt: LocalDateTime?,
        paymentDunningBlock: Boolean,
        costCategoryId: String?,
        costCategoryId2: String?,
        costAmount: Decimal?,
        exchangeRate: Decimal?,
        euTaxRate: Decimal?,
        buCode: String?,
        typeOfReceivable: String?,
        deliveryDateStart: LocalDateTime?,
        deliveryDateEnd: LocalDateTime?,
        additionalInfoJson: String?,
    ) = LegacyInvoiceMetadataRecord(
        id = id,
        documentId = documentId,
        vendorName = vendorName,
        invoiceNumber = invoiceNumber,
        invoiceDate = invoiceDate,
        dueDate = dueDate,
        netAmount = netAmount?.let(::toDecimal),
        grossAmount = grossAmount?.let(::toDecimal),
        taxAmount = taxAmount?.let(::toDecimal),
        taxRate = taxRate?.let(::toDecimal),
        currency = currency,
        iban = iban,
        paymentReference = paymentReference,
        supplierCity = supplierCity,
        vatId = vatId,
        accountNo = accountNo,
        bpAccountNo = bpAccountNo,
        deliveryDate = deliveryDate,
        bookingText = bookingText,
        taxLineItemsJson = taxLineItemsJson,
        lineItemsJson = lineItemsJson,
        paymentDetailsJson = paymentDetailsJson,
        discountTermsJson = discountTermsJson,
        invoiceType = invoiceType,
        draweeNo = draweeNo,
        orderId = orderId,
        supplierStreet = supplierStreet,
        supplierZip = supplierZip,
        supplierCountry = supplierCountry,
        supplierPhone = supplierPhone,
        supplierEmail = supplierEmail,
        shipToCountry = shipToCountry,
        shipFromCountry = shipFromCountry,
        paymentConditionsText = paymentConditionsText,
        paidAt = paidAt,
        paymentDunningBlock = paymentDunningBlock,
        costCategoryId = costCategoryId,
        costCategoryId2 = costCategoryId2,
        costAmount = costAmount?.let(::toDecimal),
        exchangeRate = exchangeRate?.let(::toDecimal),
        euTaxRate = euTaxRate?.let(::toDecimal),
        buCode = buCode,
        typeOfReceivable = typeOfReceivable,
        deliveryDateStart = deliveryDateStart,
        deliveryDateEnd = deliveryDateEnd,
        additionalInfoJson = additionalInfoJson,
    )

    /** The one write conversion: [BigDecimal] to the engine's [Decimal]; the adapter sets the scale. */
    private fun toMoney(value: BigDecimal?): Decimal? = value?.let { Decimal.parse(it.toPlainString()) }

    /** The one read conversion: the stored [Decimal] (at the column scale) to [BigDecimal], keeping the scale. */
    private fun toDecimal(value: Decimal): BigDecimal = BigDecimal(value.toPlainString())

    private companion object {
        const val IN_LIST_CHUNK = 500
        const val DEFAULT_CURRENCY = "EUR"
        const val DECEMBER = 12

        /** Stands in for an empty `IN` list while its switch is off (an empty `IN ()` is invalid on Postgres). */
        val PLACEHOLDER_LIST = listOf("")

        /** The types that are not "custom" in [storageStatistics]; `OUTGOING_INVOICE` is not among them. */
        val STANDARD_TYPES = listOf("INVOICE", "BANK_STATEMENT", "CONTRACTS", "EIGENBELEG", "ZBON_REPORT")
    }
}
