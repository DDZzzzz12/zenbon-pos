package org.example.project.features.document.data.service

/**
 * A PDF [PdfFileStore] wrote: its [filename], the [relativePath] the `documents` row stores (resolved against the
 * storage root on read), the SHA-256 [contentHash] and the [size] in bytes.
 */
data class StoredPdfFile(
    val filename: String,
    val relativePath: String,
    val contentHash: String,
    val size: Long,
)
