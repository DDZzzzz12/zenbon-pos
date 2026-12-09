package org.example.project.features.document.domain.repository

import kotlinx.datetime.LocalDateTime

/**
 * The SQL half of the unlinked-documents filters ([DocumentRecordRepository.unlinkedCandidates]), over
 * **active** documents only (the one caller always asked for them, so it is not a filter). [search] is
 * a case-insensitive filename substring (blank = off); [from] and [to] bound `uploaded_at`, both inclusive.
 * [skipLinkFilter] keeps documents that have links (today's `BANK_STATEMENT` exception). The Kassenbuch
 * exclusion is not here: it is fiscal's read, applied by the caller.
 */
data class UnlinkedDocumentFilter(
    val fileType: String? = null,
    val excludeTypes: List<String> = emptyList(),
    val search: String? = null,
    val from: LocalDateTime? = null,
    val to: LocalDateTime? = null,
    val skipLinkFilter: Boolean = false,
)
