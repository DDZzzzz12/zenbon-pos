package org.example.project.features.document.domain.repository

import org.example.project.core.domain.enums.document.ProcessingStatus
import org.example.project.features.document.domain.models.BankStatementMetadataValues
import org.example.project.features.document.domain.models.DocumentLinkRecord
import org.example.project.features.document.domain.models.DocumentRecord
import org.example.project.features.document.domain.models.DocumentStorageStatistics
import org.example.project.features.document.domain.models.LegacyBankStatementMetadataRecord
import org.example.project.features.document.domain.models.LegacyInvoiceMetadataRecord
import org.example.project.features.document.domain.models.NewDocument
import org.example.project.features.document.domain.models.NewDocumentLink
import org.example.project.features.document.domain.models.UnlinkedCandidate

/**
 * Documents, their links and the two legacy metadata tables (`documents`, `document_links`,
 * `document_invoice_metadata`, `document_bank_statement_metadata`) on any `DatabaseEngine`, as records.
 *
 * It **never opens a transaction**: every call runs inside the caller's (`Transactor.run`). The normalized
 * invoice and bank statement are not here; they are [InvoiceRecordRepository] and [BankStatementRecordRepository].
 *
 * - `document_invoice_metadata` is **frozen legacy**: [legacyInvoiceMetadataFor] reads it, and nothing writes
 *   it (`LegacyInvoiceMetadataFrozenTest` fails on any shared statement that would).
 * - `documents.processing_status` has **one writer**, [updateProcessingStatus], which stores the
 *   `ProcessingStatus` constant name; an insert leaves the `NONE` default. `processing_started_at`,
 *   `processing_retry_count` and `processing_error` are read, never written.
 * - Batch reads return a map keyed by the requested id. An id **absent** from the map has no such row:
 *   no document ([findByIds]), no link on either side ([linksTouching]) or no legacy row
 *   ([legacyInvoiceMetadataFor], [legacyBankStatementMetadataFor]). `IN` lists are chunked at 500 ids.
 * - `updated_at` is stamped from the implementation's injected clock.
 */
interface DocumentRecordRepository {
    /**
     * Inserts [document] and returns the stored row. The uploader must exist:
     * `IllegalArgumentException("Employee not found: …")` (a 400) rather than a foreign-key failure.
     */
    fun create(document: NewDocument): DocumentRecord

    fun findById(id: Long): DocumentRecord?

    fun findByIds(ids: Collection<Long>): Map<Long, DocumentRecord>

    fun exists(id: Long): Boolean

    /** Whether an **active** document with [contentHash] exists (the upload's duplicate check). */
    fun existsActiveWithContentHash(contentHash: String): Boolean

    /** Soft delete (`false`) or reactivate (`true`); stamps `updated_at`. False when there is no such row. */
    fun setActive(
        id: Long,
        active: Boolean,
    ): Boolean

    /** Replaces `metadata_json`; stamps `updated_at`. False when there is no such row. */
    fun updateMetadataJson(
        id: Long,
        metadataJson: String,
    ): Boolean

    /**
     * Stores `status.name`; stamps `updated_at`. False when there is no such row. The only writer of
     * `processing_status`.
     */
    fun updateProcessingStatus(
        id: Long,
        status: ProcessingStatus,
    ): Boolean

    fun storageStatistics(): DocumentStorageStatistics

    /** Matching documents, `uploaded_at DESC, id DESC`, paged. */
    fun search(
        filter: DocumentSearchFilter,
        offset: Int,
        limit: Int,
    ): List<DocumentRecord>

    /** The number of documents [search] matches, unpaged. */
    fun count(filter: DocumentSearchFilter): Long

    /** `(id, uploaded_at)` of every document matching [filter], unpaged; the caller excludes Kassenbuch links and pages. */
    fun unlinkedCandidates(filter: UnlinkedDocumentFilter): List<UnlinkedCandidate>

    /**
     * Links a document to a bank statement and returns the stored link. Refusals, checked in this order:
     * either end missing → `NoSuchElementException("Document not found: …")`; the statement end not a
     * `BANK_STATEMENT` → `IllegalArgumentException("Document must be of type BANK_STATEMENT")`; the pair
     * already linked → `IllegalStateException("Link already exists between these documents")`, backed by the
     * pair's unique key.
     */
    fun createLink(link: NewDocumentLink): DocumentLinkRecord

    /** Links where [documentId] is the document, by link id, then where it is the statement, by link id. */
    fun linksOf(documentId: Long): List<DocumentLinkRecord>

    /** [linksOf] for many documents; a self-link appears twice (once per side). */
    fun linksTouching(documentIds: Collection<Long>): Map<Long, List<DocumentLinkRecord>>

    /** Deletes the link; false when there is no such link. */
    fun deleteLink(linkId: Long): Boolean

    /** Read-only: `document_invoice_metadata` is frozen legacy. */
    fun legacyInvoiceMetadataFor(documentIds: Collection<Long>): Map<Long, LegacyInvoiceMetadataRecord>

    /** Read-only: every `document_invoice_metadata` row, in id order (the boot backfill's sweep). */
    fun allLegacyInvoiceMetadata(): List<LegacyInvoiceMetadataRecord>

    fun legacyBankStatementMetadataFor(documentIds: Collection<Long>): Map<Long, LegacyBankStatementMetadataRecord>

    /**
     * Inserts the legacy bank row of [documentId] (`currency` given or `EUR`). Refuses a missing document
     * (`NoSuchElementException("Document not found: …")`) and an existing row
     * (`IllegalStateException("Bank statement metadata already exists for document: …")`).
     */
    fun createBankStatementMetadata(
        documentId: Long,
        values: BankStatementMetadataValues,
    ): LegacyBankStatementMetadataRecord

    /**
     * Upserts the legacy bank row of [documentId] and stamps the document's `updated_at`. Every field is
     * written as given (so a null `transactionsJson` clears it) except `currency`, kept when null. A missing
     * document → `NoSuchElementException("Document not found: …")`.
     */
    fun saveBankStatementMetadata(
        documentId: Long,
        values: BankStatementMetadataValues,
    )
}
