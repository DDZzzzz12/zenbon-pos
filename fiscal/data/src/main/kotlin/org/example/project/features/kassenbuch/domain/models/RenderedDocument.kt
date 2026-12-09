package org.example.project.features.kassenbuch.domain.models

import kotlinx.datetime.LocalDateTime

/**
 * A generated document (today: the Z-Bon report) that `KassenbuchDocuments.renderZBonReport` rendered and wrote to the
 * document storage, with no `documents` row yet: everything `recordZBonReport` needs to insert that row later, in a
 * transaction, without rendering again.
 *
 * [filename] and [relativePath] (against the storage root, the form the row stores, month folder included) name the
 * file; [fileSize] and [contentHash] (SHA-256, hex) describe its bytes. [generatedAt] is the wall-clock time the
 * render took, the one the file name and month folder were derived from; the row stores it as its `uploaded_at`.
 * [documentType] is the row's `file_type` (`ZBON_REPORT`).
 *
 * A rendered document that is never recorded leaves its file in the storage with no row pointing at it. Nothing
 * cleans such a file up.
 */
data class RenderedDocument(
    val filename: String,
    val relativePath: String,
    val fileSize: Long,
    val contentHash: String,
    val generatedAt: LocalDateTime,
    val documentType: String,
)
