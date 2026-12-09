package org.example.project.features.document.data.service

import org.example.project.core.domain.dto.document.DocumentSummaryDto
import org.example.project.core.domain.dto.report.ZBonDto
import org.example.project.core.domain.dto.setup.ShopConfigurationDto
import org.example.project.core.domain.enums.document.DocumentType
import org.example.project.features.document.domain.mapper.toSummaryDto
import org.example.project.features.document.domain.models.GeneratedPdfFile
import org.example.project.features.document.domain.repository.DocumentRecordRepository
import org.example.project.features.document.domain.service.DocumentManagementService
import org.example.project.features.document.domain.service.PdfGenerationService
import org.example.project.features.kassenbuch.domain.models.EigenbelegContent
import org.example.project.features.kassenbuch.domain.models.RenderedDocument
import org.example.project.features.kassenbuch.domain.models.RenderedEigenbeleg
import org.example.project.features.kassenbuch.domain.repository.KassenbuchRecordRepository
import org.example.project.features.kassenbuch.domain.service.KassenbuchDocuments
import org.example.project.pdf.generator.generateKassenmeldungPdfBytes
import org.example.project.pdf.generator.generateZBonReportPdfBytes
import org.slf4j.LoggerFactory
import java.util.UUID

/**
 * The accounting side of [KassenbuchDocuments]: a thin delegation to the document services, so the
 * fiscal callers see the same documents, files and transactions as when they called those services
 * themselves. The delegates keep their own behaviour. The three lookups read [documents] (records) inside the
 * caller's transaction. The Z-Bon report link is written through [kassenbuch] in the caller's transaction, so the
 * document row and the link commit or roll back together.
 *
 * The Eigenbeleg and the Z-Bon report each come in two halves: [renderEigenbeleg] is `renderEigenbelegPdf` and
 * [renderZBonReport] `renderZBonReportPdf` (file only, no transaction), [recordEigenbeleg] and [recordZBonReport]
 * are `recordGeneratedPdf` (row only, in the caller's transaction; the Z-Bon report's link with it).
 */
class KassenbuchDocumentsImpl(
    private val pdfGenerationService: PdfGenerationService,
    private val documentManagementService: DocumentManagementService,
    private val documents: DocumentRecordRepository,
    private val kassenbuch: KassenbuchRecordRepository,
) : KassenbuchDocuments {
    private val logger = LoggerFactory.getLogger(KassenbuchDocumentsImpl::class.java)

    override suspend fun renderEigenbeleg(content: EigenbelegContent): RenderedEigenbeleg {
        val file =
            pdfGenerationService.renderEigenbelegPdf(
                belegNr = content.belegNr,
                date = content.date,
                entryType = content.entryType,
                amount = content.amount,
                description = content.description,
                employeeId = content.employeeId,
                correctsBelegNr = content.correctsBelegNr,
                correctsDate = content.correctsDate,
                reason = content.reason,
            )
        return RenderedEigenbeleg(
            content = content,
            filename = file.filename,
            relativePath = file.relativePath,
            fileSize = file.fileSize,
            contentHash = file.contentHash,
            uploadedAt = file.generatedAt,
        )
    }

    override fun recordEigenbeleg(rendered: RenderedEigenbeleg): Long {
        val file =
            GeneratedPdfFile(
                filename = rendered.filename,
                relativePath = rendered.relativePath,
                fileSize = rendered.fileSize,
                contentHash = rendered.contentHash,
                generatedAt = rendered.uploadedAt,
            )
        val record = pdfGenerationService.recordGeneratedPdf(file, EIGENBELEG, rendered.content.employeeId)
        logger.info("recordEigenbeleg: recorded Eigenbeleg PDF for KB-{}: {}", rendered.content.belegNr, record.filename)
        return record.id
    }

    override suspend fun renderZBonReport(zBon: ZBonDto.ZBonResponseDto): RenderedDocument {
        val file = pdfGenerationService.renderZBonReportPdf(zBon)
        return RenderedDocument(
            filename = file.filename,
            relativePath = file.relativePath,
            fileSize = file.fileSize,
            contentHash = file.contentHash,
            generatedAt = file.generatedAt,
            documentType = DocumentType.ZBON_REPORT.name,
        )
    }

    /** The row and the link in the caller's transaction (no `tx.run` of its own), so they commit or roll back together. */
    override fun recordZBonReport(
        rendered: RenderedDocument,
        employeeId: UUID,
        kassenbuchHeaderId: Long?,
    ): Long {
        val file =
            GeneratedPdfFile(
                filename = rendered.filename,
                relativePath = rendered.relativePath,
                fileSize = rendered.fileSize,
                contentHash = rendered.contentHash,
                generatedAt = rendered.generatedAt,
            )
        val documentId = pdfGenerationService.recordGeneratedPdf(file, rendered.documentType, employeeId).id
        logger.info("recordZBonReport: recorded Z-Bon PDF {}: {}", documentId, rendered.filename)
        // An unknown entry leaves the report unlinked and logs nothing.
        if (kassenbuchHeaderId != null && kassenbuch.setLinkedDocument(kassenbuchHeaderId, documentId)) {
            logger.info("recordZBonReport: linked Z-Bon PDF {} to KB header {}", documentId, kassenbuchHeaderId)
        }
        return documentId
    }

    override suspend fun copyDocument(
        sourceDocumentId: Long,
        copiedBy: UUID,
    ): Long = documentManagementService.copyDocument(sourceDocumentId, copiedBy)

    override suspend fun documentBytes(documentId: Long): ByteArray = documentManagementService.getDocumentFile(documentId).readBytes()

    override fun documentExists(documentId: Long): Boolean = documents.exists(documentId)

    override fun linkedDocumentOf(documentId: Long?): DocumentSummaryDto? = documentId?.let(documents::findById)?.toSummaryDto()

    /** The first linked document, in the given order, that is a Z-Bon report; the linked rows are read in one batch. */
    override fun storedZBonReportId(linkedDocumentIds: List<Long>): Long? {
        val linked = documents.findByIds(linkedDocumentIds)
        return linkedDocumentIds.firstOrNull { linked[it]?.fileType == DocumentType.ZBON_REPORT.name }
    }

    override fun zBonReportPdf(zBon: ZBonDto.ZBonResponseDto): ByteArray = generateZBonReportPdfBytes(zBon)

    override fun kassenmeldungPdf(data: ShopConfigurationDto.KassenMeldungResponseDto): ByteArray = generateKassenmeldungPdfBytes(data)

    private companion object {
        /** The `documents.file_type` of an Eigenbeleg, as `recordEigenbeleg` stores it. */
        const val EIGENBELEG = "EIGENBELEG"
    }
}
