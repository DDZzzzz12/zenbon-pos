package org.example.project.features.kassenbuch.domain.models

import kotlinx.datetime.LocalDateTime

/**
 * An Eigenbeleg that `KassenbuchDocuments.renderEigenbeleg` rendered and wrote to the document storage, with no
 * `documents` row yet: everything `recordEigenbeleg` needs to insert that row later, in another transaction, without
 * rendering again.
 *
 * [content] is what the PDF says. [filename] and [relativePath] (against the storage root, the form the row stores,
 * month folder included) name the file; [fileSize] and [contentHash] (SHA-256, hex) describe its bytes. [uploadedAt]
 * is the wall-clock time the render took, the one the file name and month folder were derived from; the row
 * stores it as its `uploaded_at`.
 *
 * A rendered Eigenbeleg that is never recorded leaves its file in the storage with no row pointing at it, as a
 * failed insert does today. Nothing cleans such a file up.
 */
data class RenderedEigenbeleg(
    val content: EigenbelegContent,
    val filename: String,
    val relativePath: String,
    val fileSize: Long,
    val contentHash: String,
    val uploadedAt: LocalDateTime,
)
