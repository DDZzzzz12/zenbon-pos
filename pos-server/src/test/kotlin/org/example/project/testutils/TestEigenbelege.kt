package org.example.project.testutils

import org.example.project.db.Transactor
import org.example.project.features.document.domain.service.PdfGenerationService
import java.util.UUID

/**
 * Test-only render-and-record of an Eigenbeleg, the way `KassenbuchDocuments.renderEigenbeleg`/`recordEigenbeleg`
 * do it: [PdfGenerationService.renderEigenbelegPdf] first (the file, no row, no transaction of its own), then
 * [PdfGenerationService.recordGeneratedPdf] in [tx]`.run(write = true)`, which joins a caller's open
 * transaction. Returns the new `documents` row's id.
 */
suspend fun PdfGenerationService.generateEigenbeleg(
    tx: Transactor,
    belegNr: String,
    date: String,
    entryType: String,
    amount: String,
    description: String,
    employeeId: UUID,
    correctsBelegNr: String? = null,
    correctsDate: String? = null,
    reason: String? = null,
): Long {
    val file = renderEigenbelegPdf(belegNr, date, entryType, amount, description, employeeId, correctsBelegNr, correctsDate, reason)
    return tx.run(write = true) { recordGeneratedPdf(file, "EIGENBELEG", employeeId) }.id
}
