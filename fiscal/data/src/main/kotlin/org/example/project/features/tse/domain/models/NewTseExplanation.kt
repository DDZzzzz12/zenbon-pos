package org.example.project.features.tse.domain.models

import org.example.project.core.domain.enums.tse.TseExplanationCategory
import org.example.project.core.domain.enums.tse.TseExplanationSource

/** An entry for the TSE explanation register, before it is stored: the repository assigns id and time. */
data class NewTseExplanation(
    val tseSerialHex: String,
    val tanrFrom: Long,
    val tanrTo: Long,
    val category: TseExplanationCategory,
    val text: String,
    val source: TseExplanationSource,
    val createdByEmployeeId: String?,
    val supersedesId: Long?,
)
