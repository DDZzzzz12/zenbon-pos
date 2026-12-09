package org.example.project.features.document.domain.models

import kotlinx.datetime.LocalDateTime
import java.util.UUID

/**
 * The caller-supplied columns of a new `documents` row. The row is stored active, with `updated_at` null and
 * `processing_status` at its `NONE` default; [uploadedBy] must name an existing employee.
 */
data class NewDocument(
    val filename: String,
    val fileType: String,
    val filePath: String,
    val fileSize: Long,
    val uploadedAt: LocalDateTime,
    val uploadedBy: UUID,
    val contentHash: String,
    val metadataJson: String? = null,
    val ocrText: String? = null,
    val mediaType: String = "application/pdf",
)
