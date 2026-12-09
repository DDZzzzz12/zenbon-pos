package org.example.project.features.document.domain.models

import kotlinx.datetime.LocalDateTime

/**
 * A generated PDF written to the document storage, with no `documents` row yet: its [filename], the [relativePath]
 * the row stores (against the storage root, month folder included), its [fileSize] in bytes, its SHA-256
 * [contentHash] (hex) and [generatedAt], the wall-clock time the file name and month folder were derived from, which
 * the row stores as `uploaded_at`. `PdfGenerationService.recordGeneratedPdf` turns it into the row.
 */
data class GeneratedPdfFile(
    val filename: String,
    val relativePath: String,
    val fileSize: Long,
    val contentHash: String,
    val generatedAt: LocalDateTime,
)
