/**
 * PDF Generation Service Interface
 *
 * Defines the contract for PDF document generation operations.
 * Handles conversion of business entities (Bills) to PDF format.
 *
 * Service Layer Responsibility:
 * - Business logic for PDF generation
 * - Return DTOs (not entities)
 * - Control transaction boundaries
 * - Coordinate between repositories
 *
 * Throws [org.example.project.infrastructure.errors.PosException] on errors;
 * the global StatusPages handler converts to application/problem+json.
 * Migrated from Result<T, Error> in Stage B Batch 6.
 *
 * @since 2.0.0
 * @author Generated with Claude Code
 */
package org.example.project.features.document.domain.service

import org.example.project.core.domain.dto.report.ZBonDto
import org.example.project.features.document.domain.models.DocumentRecord
import org.example.project.features.document.domain.models.GeneratedPdfFile
import org.example.project.features.printer.domain.service.ReceiptPdfRenderer
import java.util.UUID

/**
 * Service interface for PDF generation operations.
 *
 * Converts business entities to PDF documents with proper formatting,
 * storage organization, and metadata tracking.
 */
interface PdfGenerationService : ReceiptPdfRenderer {
    /**
     * Generates a formal invoice (Rechnung) PDF in letter format.
     *
     * Creates a professional A4 invoice document with:
     * - Shop/company header with contact information
     * - Customer address section
     * - Invoice details (number, date, customer number)
     * - Itemized product/service list with prices
     * - VAT breakdown and totals
     * - Bank account information for payment
     * - Legal footer text (including Kleinunternehmerregelung if applicable)
     *
     * Note: The caller is responsible for deleting the temp file after sending response.
     *
     * @param bill Bill response DTO with all bill data
     * @param tseQrCodeData Optional TSE QR code data for DSFinV-K compliance
     * @param request Generation request containing bill ID, customer info, and preferences
     * @param employeeId Employee number of the user generating the invoice
     * @return Temporary File containing the generated PDF
     */

    /**
     * Renders an Eigenbeleg (self-issued receipt) PDF for a Kassenbuch entry, the half before its record: reads the
     * shop header, renders the Eigenbeleg PDF (a Storno-Eigenbeleg titled "Storno-Eigenbeleg Nr. …", with "Storniert:"
     * and "Grund:" rows, for a non-blank [correctsBelegNr]) and writes it to the document storage under
     * `EIGENBELEGE/{YYYY-MM}/`. Writes **no** `documents` row; [recordGeneratedPdf] does. Opens no write transaction
     * and holds none while it renders or writes the file; the shop read joins the caller's transaction or runs in a
     * short read transaction of its own. A rendered file that is never recorded stays in the storage with no row.
     */
    suspend fun renderEigenbelegPdf(
        belegNr: String,
        date: String,
        entryType: String,
        amount: String,
        description: String,
        employeeId: UUID,
        correctsBelegNr: String? = null,
        correctsDate: String? = null,
        reason: String? = null,
    ): GeneratedPdfFile

    /**
     * The record half: inserts the `documents` row of a generated [file] of [documentType] (`EIGENBELEG`,
     * `ZBON_REPORT`), uploaded by [employeeId] at the file's `generatedAt`, as `application/pdf`. Runs in the
     * **caller's** transaction and opens none, so it must be called inside one.
     */
    fun recordGeneratedPdf(
        file: GeneratedPdfFile,
        documentType: String,
        employeeId: UUID,
    ): DocumentRecord

    /**
     * Renders the Z-Bon report PDF (a full A4 PDF replicating the ESC/POS Z-Bon layout) and writes it to the document storage
     * under `ZBON_REPORT/{YYYY-MM}/`. Writes **no** `documents` row ([recordGeneratedPdf] does) and opens no
     * transaction. A rendered file that is never recorded stays in the storage with no row.
     */
    suspend fun renderZBonReportPdf(zBon: ZBonDto.ZBonResponseDto): GeneratedPdfFile
}
