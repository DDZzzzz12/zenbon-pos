package org.example.project.features.document.domain.models

import kotlinx.datetime.LocalDateTime
import java.util.UUID

/** A link to create from [documentId] to the bank statement [bankStatementDocumentId]. */
data class NewDocumentLink(
    val documentId: Long,
    val bankStatementDocumentId: Long,
    val linkedBy: UUID,
    val linkedAt: LocalDateTime,
    val notes: String? = null,
)
