package org.example.project.features.document.domain.models

import kotlinx.datetime.LocalDateTime

/** One `document_links` row. [linkedBy] is stored as text (an employee UUID string). */
data class DocumentLinkRecord(
    val id: Long,
    val documentId: Long,
    val bankStatementDocumentId: Long,
    val linkedBy: String,
    val linkedAt: LocalDateTime,
    val notes: String?,
)
