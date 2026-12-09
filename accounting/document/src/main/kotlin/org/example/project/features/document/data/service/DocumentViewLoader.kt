package org.example.project.features.document.data.service

import org.example.project.features.allocation.domain.repository.AllocationRepository
import org.example.project.features.document.domain.mapper.BankStatementAggregate
import org.example.project.features.document.domain.mapper.DocumentView
import org.example.project.features.document.domain.mapper.DocumentViewParts
import org.example.project.features.document.domain.mapper.InvoiceAggregate
import org.example.project.features.document.domain.models.DocumentLinkRecord
import org.example.project.features.document.domain.models.DocumentRecord
import org.example.project.features.document.domain.repository.BankStatementRecordRepository
import org.example.project.features.document.domain.repository.DocumentRecordRepository
import org.example.project.features.document.domain.repository.InvoiceRecordRepository
import org.example.project.features.document.domain.service.DocumentKassenbuchLinkResolver
import org.example.project.features.employee.domain.repository.EmployeeRepository

/**
 * Loads the [DocumentView] of every document on a page with a **fixed number of queries**, whatever the
 * page's size. It replaces the lazy entity graph the mapper used to walk (uploader, links and their ends,
 * both legacy rows, one Kassenbuch query per row).
 *
 * It never opens a transaction: call it inside the caller's, and map the views in the same one.
 * The normalized invoice is read on records ([invoices], then one [aggregates] batch), and so is the normalized
 * bank statement ([statements]: the earliest statement of each document, plus its entries in one batch when
 * the parts ask for them), and so are the allocation counts ([allocations]).
 */
class DocumentViewLoader(
    private val documents: DocumentRecordRepository,
    private val allocations: AllocationRepository,
    private val invoices: InvoiceRecordRepository,
    private val aggregates: InvoiceAggregateLoader,
    private val statements: BankStatementRecordRepository,
    private val employees: EmployeeRepository,
    private val kassenbuchLinks: DocumentKassenbuchLinkResolver,
) {
    /** The view of each document in [page], keyed by document id. [parts] chooses the optional reads. */
    fun load(
        page: List<DocumentRecord>,
        parts: DocumentViewParts,
    ): Map<Long, DocumentView> {
        if (page.isEmpty()) return emptyMap()
        val ids = page.map { it.id }

        val links = documents.linksTouching(ids)
        val filenames = if (parts.linkSummaries) linkEndFilenames(page, links) else emptyMap()
        val legacyInvoices = documents.legacyInvoiceMetadataFor(ids)
        val legacyStatements = documents.legacyBankStatementMetadataFor(ids)
        // The foreign key guarantees every uploader exists; a miss is a 500, as a missing entity was.
        val uploaderNumbers = employees.employeeNumbersByIds(page.map { it.uploadedBy }.distinct())
        val kassenbuch = kassenbuchLinks.findLinkedKassenbuchFor(ids)
        val invoicesByDocument = if (parts.normalizedAggregates) normalizedInvoices(ids) else emptyMap()
        val statementsByDocument = if (parts.normalizedAggregates) normalizedStatements(ids, parts.statementEntries) else emptyMap()
        val allocationCounts = if (parts.allocationCounts) allocations.bankTransactionCountsByDocuments(ids) else emptyMap()

        return page.associate { record ->
            val documentLinks = links[record.id].orEmpty()
            record.id to
                DocumentView(
                    links = documentLinks,
                    linkedFilenames = filenames.filterKeys { id -> documentLinks.any { it.touches(id) } },
                    legacyInvoice = legacyInvoices[record.id],
                    legacyStatement = legacyStatements[record.id],
                    uploaderNumber = uploaderNumbers.getValue(record.uploadedBy),
                    kassenbuch = kassenbuch[record.id],
                    invoice = invoicesByDocument[record.id],
                    bankStatement = statementsByDocument[record.id],
                    allocationCount = allocationCounts[record.id] ?: 0,
                )
        }
    }

    /** The earliest invoice of each document, as an aggregate; documents without one are absent. */
    private fun normalizedInvoices(ids: List<Long>): Map<Long, InvoiceAggregate> {
        val firstByDocument = invoices.firstBySourceDocuments(ids)
        val loaded = aggregates.load(firstByDocument.values)
        return firstByDocument.mapValues { (_, invoice) -> loaded.getValue(invoice.id) }
    }

    /**
     * The earliest statement of each document, as an aggregate; documents without one are absent. The entries
     * are read in one batch when [withEntries], else left null (not loaded).
     */
    private fun normalizedStatements(
        ids: List<Long>,
        withEntries: Boolean,
    ): Map<Long, BankStatementAggregate> {
        val firstByDocument = statements.firstBySourceDocuments(ids)
        val entries = if (withEntries) statements.transactionsOf(firstByDocument.values.map { it.id }) else null
        return firstByDocument.mapValues { (_, statement) ->
            BankStatementAggregate(statement, entries?.let { it[statement.id].orEmpty() })
        }
    }

    /** Filename by id for every link end; ends outside [page] are read in one batch. */
    private fun linkEndFilenames(
        page: List<DocumentRecord>,
        links: Map<Long, List<DocumentLinkRecord>>,
    ): Map<Long, String> {
        val onPage = page.associate { it.id to it.filename }
        val ends =
            links.values
                .flatten()
                .flatMap { listOf(it.documentId, it.bankStatementDocumentId) }
                .toSet()
        val missing = ends - onPage.keys
        return onPage + documents.findByIds(missing).mapValues { it.value.filename }
    }

    private fun DocumentLinkRecord.touches(documentId: Long): Boolean = this.documentId == documentId || bankStatementDocumentId == documentId
}
