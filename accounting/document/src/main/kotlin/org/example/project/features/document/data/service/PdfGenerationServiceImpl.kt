/**
 * PDF Generation Service Implementation
 *
 * Thin orchestrator that delegates actual PDF rendering to the server-pdf module.
 * Handles service-level concerns: error wrapping, logging, coroutine context,
 * and coordination with other services (shop info, QR codes).
 *
 * CRITICAL ARCHITECTURE PATTERN:
 * - Opens no transaction: the one row it writes ([recordGeneratedPdf]) goes into the caller's
 * - All OpenPDF usage is encapsulated in server-pdf generators
 * - Reuses PrintFormatterService logic for content formatting
 *
 * Throws [PosException] on errors; the global StatusPages handler converts to
 * application/problem+json. Migrated from Result<T, Error> in Stage B Batch 6.
 *
 * @since 2.0.0
 * @author Generated with Claude Code
 */
package org.example.project.features.document.data.service

import io.ktor.http.HttpStatusCode
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.datetime.TimeZone
import kotlinx.datetime.toLocalDateTime
import org.example.project.core.config.IShopConfigurationManager
import org.example.project.core.domain.dto.bill.BillDto
import org.example.project.core.domain.dto.order.OrderDto
import org.example.project.core.domain.dto.order.OrderItemDto
import org.example.project.core.domain.dto.report.ZBonDto
import org.example.project.core.domain.dto.setup.ShopHeaderData
import org.example.project.core.error.PosErrorCode
import org.example.project.features.document.domain.models.DocumentRecord
import org.example.project.features.document.domain.models.GeneratedPdfFile
import org.example.project.features.document.domain.models.NewDocument
import org.example.project.features.document.domain.repository.DocumentRecordRepository
import org.example.project.features.document.domain.service.PdfGenerationService
import org.example.project.features.setup.domain.service.ShopInfoService
import org.example.project.infrastructure.errors.PosException
import org.example.project.pdf.generator.generateBillReceiptPdfBytes
import org.example.project.pdf.generator.generateEigenbelegPdfBytes
import org.example.project.pdf.generator.generateOrderReceiptPdfBytes
import org.example.project.pdf.generator.generateReferencePrintPdfBytes
import org.example.project.pdf.generator.generateTestPagePdfBytes
import org.example.project.pdf.generator.generateZBonReportPdfBytes
import org.slf4j.LoggerFactory
import java.io.IOException
import java.util.UUID
import kotlin.time.Clock
import kotlin.time.ExperimentalTime

/**
 * Implementation of PDF generation service delegating to server-pdf generators.
 *
 * Generates professional PDF documents from bills with
 * letter format layout and multi-language support.
 *
 * **Transactions.** Rendering and the file write run outside any repository call, and this class opens no
 * transaction. The only row it writes, the `documents` row of a generated Eigenbeleg or Z-Bon report, is inserted by
 * [recordGeneratedPdf] in the **caller's** transaction, so it commits or rolls back with the Kassenbuch entry or Z-Bon
 * that asked for it. A caller renders outside its transaction ([renderEigenbelegPdf], [renderZBonReportPdf]: file
 * only) and records inside it (row only).
 */
@OptIn(ExperimentalTime::class)
class PdfGenerationServiceImpl(
    private val documents: DocumentRecordRepository,
    private val shopInfoService: ShopInfoService,
    private val configManager: IShopConfigurationManager,
) : PdfGenerationService {
    private val logger = LoggerFactory.getLogger(PdfGenerationServiceImpl::class.java)

    /**
     * Generates a compact receipt-style PDF from a bill for IPP printing.
     */
    override suspend fun generateBillReceiptPdf(
        bill: BillDto.BillResponseDto,
        shopHeader: ShopHeaderData,
    ): ByteArray =
        withContext(Dispatchers.IO) {
            try {
                generateBillReceiptPdfBytes(bill, shopHeader)
            } catch (e: IOException) {
                logger.error("generateBillReceiptPdf: I/O failure", e)
                throw pdfGenerationFailed(e.message ?: "I/O failure", cause = e)
            } catch (e: Exception) {
                logger.error("generateBillReceiptPdf: failed to generate bill receipt PDF", e)
                throw pdfGenerationFailed(e.message ?: "Render failed", cause = e)
            }
        }

    /**
     * Generates a compact receipt-style PDF from an order for IPP printing.
     */
    override suspend fun generateOrderReceiptPdf(
        order: OrderDto.OrderResponseDto,
        takeAway: Boolean,
    ): ByteArray =
        withContext(Dispatchers.IO) {
            try {
                generateOrderReceiptPdfBytes(order, takeAway)
            } catch (e: IOException) {
                logger.error("generateOrderReceiptPdf: I/O failure", e)
                throw pdfGenerationFailed(e.message ?: "I/O failure", cause = e)
            } catch (e: Exception) {
                logger.error("generateOrderReceiptPdf: failed to generate order receipt PDF", e)
                throw pdfGenerationFailed(e.message ?: "Render failed", cause = e)
            }
        }

    /**
     * Generates a compact reference print PDF from open order items for IPP printing.
     */
    override suspend fun generateReferencePrintPdf(
        shopHeader: ShopHeaderData,
        tableNumber: String,
        employeeNumber: String,
        dateTime: String,
        items: List<OrderItemDto.OrderItemResponseDto>,
    ): ByteArray =
        withContext(Dispatchers.IO) {
            try {
                generateReferencePrintPdfBytes(shopHeader, tableNumber, employeeNumber, dateTime, items)
            } catch (e: IOException) {
                logger.error("generateReferencePrintPdf: I/O failure", e)
                throw pdfGenerationFailed(e.message ?: "I/O failure", cause = e)
            } catch (e: Exception) {
                logger.error("generateReferencePrintPdf: failed", e)
                throw pdfGenerationFailed(e.message ?: "Render failed", cause = e)
            }
        }

    /** Reads the shop header, renders the Eigenbeleg and writes its file; no row (see the interface). */
    override suspend fun renderEigenbelegPdf(
        belegNr: String,
        date: String,
        entryType: String,
        amount: String,
        description: String,
        employeeId: UUID,
        correctsBelegNr: String?,
        correctsDate: String?,
        reason: String?,
    ): GeneratedPdfFile {
        val shopInfo =
            shopInfoService.getShopInfoById(1L)
                ?: throw resourceNotFound("Shop info not found")

        // Generate PDF bytes
        val pdfBytes =
            withContext(Dispatchers.IO) {
                try {
                    generateEigenbelegPdfBytes(
                        belegNr = belegNr,
                        date = date,
                        entryType = entryType,
                        amount = amount,
                        description = description,
                        shopName = shopInfo.shopName,
                        shopAddress = shopInfo.shopAddress,
                        correctsBelegNr = correctsBelegNr,
                        correctsDate = correctsDate,
                        reason = reason,
                    )
                } catch (e: IOException) {
                    logger.error("renderEigenbelegPdf: I/O failure rendering PDF for KB-{}", belegNr, e)
                    throw pdfGenerationFailed(e.message ?: "I/O failure", cause = e)
                } catch (e: Exception) {
                    logger.error("renderEigenbelegPdf: failed to render Eigenbeleg PDF for KB-{}", belegNr, e)
                    throw pdfGenerationFailed(e.message ?: "Render failed", cause = e)
                }
            }

        return writePdfFile(pdfBytes = pdfBytes, documentType = EIGENBELEG, identifier = "Nr$belegNr")
    }

    /** Renders the Z-Bon report and writes its file; no row, no transaction (see the interface). */
    override suspend fun renderZBonReportPdf(zBon: ZBonDto.ZBonResponseDto): GeneratedPdfFile {
        // Generate PDF bytes
        val pdfBytes =
            withContext(Dispatchers.IO) {
                try {
                    generateZBonReportPdfBytes(zBon)
                } catch (e: IOException) {
                    logger.error("generateZBonReportPdf: I/O failure rendering Z-Bon PDF for #{}", zBon.id, e)
                    throw pdfGenerationFailed(e.message ?: "I/O failure", cause = e)
                } catch (e: Exception) {
                    logger.error("generateZBonReportPdf: failed to render Z-Bon PDF for #{}", zBon.id, e)
                    throw pdfGenerationFailed(e.message ?: "Render failed", cause = e)
                }
            }

        // Save to disk; the DB record is the caller's (recordGeneratedPdf)
        return writePdfFile(pdfBytes = pdfBytes, documentType = ZBON_REPORT, identifier = "Nr${zBon.zbonNummer}")
    }

    /** Inserts the generated file's `documents` row in the caller's transaction (see the interface). */
    override fun recordGeneratedPdf(
        file: GeneratedPdfFile,
        documentType: String,
        employeeId: UUID,
    ): DocumentRecord =
        documents.create(
            NewDocument(
                filename = file.filename,
                fileType = documentType,
                filePath = file.relativePath,
                fileSize = file.fileSize,
                uploadedAt = file.generatedAt,
                uploadedBy = employeeId,
                contentHash = file.contentHash,
                mediaType = "application/pdf",
            ),
        )

    /**
     * Saves PDF bytes to disk through [PdfFileStore] (the one storage path, shared with the sales-invoice archive),
     * outside any transaction, and returns what the `documents` row needs. The wall-clock time read here names the
     * file, picks its month folder and becomes the row's `uploaded_at`.
     */
    private suspend fun writePdfFile(
        pdfBytes: ByteArray,
        documentType: String,
        identifier: String,
    ): GeneratedPdfFile {
        val now = Clock.System.now().toLocalDateTime(TimeZone.currentSystemDefault())
        val documentStoragePath = configManager.getDocumentStoragePath()
        val file = withContext(Dispatchers.IO) { PdfFileStore.write(pdfBytes, documentType, identifier, documentStoragePath, now) }
        return GeneratedPdfFile(
            filename = file.filename,
            relativePath = file.relativePath,
            fileSize = file.size,
            contentHash = file.contentHash,
            generatedAt = now,
        )
    }

    /**
     * Generates a simple test page PDF for IPP printer testing.
     */
    override suspend fun generateTestPage(
        locationName: String,
        printerUri: String,
        timestamp: String,
    ): ByteArray =
        withContext(Dispatchers.IO) {
            generateTestPagePdfBytes(
                locationName = locationName,
                printerUri = printerUri,
                timestamp = timestamp,
            )
        }

    // --- PosException helpers ---

    private fun pdfGenerationFailed(
        msg: String,
        cause: Throwable? = null,
    ) = PosException(
        PosErrorCode.INTERNAL_ERROR,
        HttpStatusCode.InternalServerError,
        "PDF generation failed: $msg",
        cause = cause,
    )

    private fun resourceNotFound(what: String) =
        PosException(
            PosErrorCode.RESOURCE_NOT_FOUND,
            HttpStatusCode.NotFound,
            what,
        )

    private companion object {
        const val EIGENBELEG = "EIGENBELEG"
        const val ZBON_REPORT = "ZBON_REPORT"
    }
}
