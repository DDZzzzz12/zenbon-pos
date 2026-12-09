package org.example.project.features.document.domain.models

import kotlinx.datetime.LocalDateTime

/** A document matching the unlinked-documents filters, before the Kassenbuch exclusion and paging. */
data class UnlinkedCandidate(
    val id: Long,
    val uploadedAt: LocalDateTime,
)
