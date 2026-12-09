package org.example.project.features.kassenbuch.domain.service

import org.example.project.core.domain.dto.document.DocumentSummaryDto
import org.example.project.core.domain.dto.report.ZBonDto
import org.example.project.core.domain.dto.setup.ShopConfigurationDto
import org.example.project.features.kassenbuch.domain.models.EigenbelegContent
import org.example.project.features.kassenbuch.domain.models.RenderedDocument
import org.example.project.features.kassenbuch.domain.models.RenderedEigenbeleg
import java.util.UUID

/**
 * The documents the Kassenbuch and the Z-Bon closing need from the accounting area: the Eigenbelege
 * and the Z-Bon report they store and link, the stored files they read back, and the Kassenmeldung PDF.
 *
 * Document storage, PDF rendering and the `Document` model belong to accounting (spec §13); the
 * fiscal code reaches them only through this port, implemented in accounting. A parameter names a
 * document by its id, never by an accounting model type.
 *
 * Methods marked "ambient transaction" read or write rows and must be called inside the caller's
 * transaction; an implementation never opens one of its own around them, so the stored document
 * commits or rolls back with the Kassenbuch entry that links it.
 */
interface KassenbuchDocuments {
    /**
     * Renders the Eigenbeleg [content] says and writes the PDF to the document storage; writes **no** `documents` row.
     * Call it outside any transaction: it never opens a write transaction, holds none while it renders or writes, and
     * its only database access is the shop header read for the PDF's letterhead (a short read of its own, or a
     * read in the caller's transaction when one is open).
     *
     * The returned [RenderedEigenbeleg] carries everything [recordEigenbeleg] needs, so the row can be recorded later
     * in another transaction without rendering again. A render that is never recorded leaves its file in the storage
     * with no row; nothing removes it.
     */
    suspend fun renderEigenbeleg(content: EigenbelegContent): RenderedEigenbeleg

    /**
     * Inserts the `documents` row of a [rendered] Eigenbeleg and returns its id (type `EIGENBELEG`, the file's name, path, size and hash, `uploaded_at` = the render's time, uploaded by
     * the content's employee, `application/pdf`, active, processing status at its default). Ambient transaction: it
     * opens none, so the row commits or rolls back with the caller.
     */
    fun recordEigenbeleg(rendered: RenderedEigenbeleg): Long

    /**
     * Renders the Z-Bon report PDF of [zBon] and writes it to the document storage; writes **no** `documents` row and
     * reads nothing from the database. Call it outside any transaction. A render that is never recorded leaves its
     * file in the storage with no row.
     */
    suspend fun renderZBonReport(zBon: ZBonDto.ZBonResponseDto): RenderedDocument

    /**
     * Inserts the `documents` row of a [rendered] Z-Bon report (type `ZBON_REPORT`, the file's name, path, size and
     * hash, `uploaded_at` = the render's time, uploaded by [employeeId], `application/pdf`), links it to entry [kassenbuchHeaderId] when given and the entry exists (an unknown entry leaves
     * it unlinked) and returns its id. Ambient transaction: it opens none, so the row and the link commit or roll back
     * together with the caller.
     */
    fun recordZBonReport(
        rendered: RenderedDocument,
        employeeId: UUID,
        kassenbuchHeaderId: Long?,
    ): Long

    /** Copies a stored document (file and row) and returns the copy's id; a correction's re-entry gets its own. */
    suspend fun copyDocument(
        sourceDocumentId: Long,
        copiedBy: UUID,
    ): Long

    /** The stored file of a document, as bytes; throws when the row or the file is missing. */
    suspend fun documentBytes(documentId: Long): ByteArray

    /** Whether a document with this id exists. Ambient transaction. */
    fun documentExists(documentId: Long): Boolean

    /** The summary of document [documentId] (an entry's `linked_document_id`), or null for null or a missing row. Ambient transaction. */
    fun linkedDocumentOf(documentId: Long?): DocumentSummaryDto?

    /** The first of [linkedDocumentIds], in the given order, that is a Z-Bon report document, or null. Ambient transaction. */
    fun storedZBonReportId(linkedDocumentIds: List<Long>): Long?

    /** Renders the Z-Bon report PDF without storing it (the download's fallback when no stored file is left). */
    fun zBonReportPdf(zBon: ZBonDto.ZBonResponseDto): ByteArray

    /** Renders the Kassenmeldung (§ 146a Abs. 4 AO) record as a PDF. */
    fun kassenmeldungPdf(data: ShopConfigurationDto.KassenMeldungResponseDto): ByteArray
}
