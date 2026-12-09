package org.example.project.features.tse.domain.models

import kotlinx.datetime.LocalDateTime
import org.example.project.core.domain.enums.tse.TseExplanationCategory
import org.example.project.core.domain.enums.tse.TseExplanationSource

/**
 * One stored entry of the TSE explanation register (`tse_explanation`). [createdByEmployeeId] is the
 * author as stored (no foreign key, any spelling); [supersedesId] names the entry this one corrects.
 */
data class TseExplanationRecord(
    val id: Long,
    val tseSerialHex: String,
    val tanrFrom: Long,
    val tanrTo: Long,
    val category: TseExplanationCategory,
    val text: String,
    val source: TseExplanationSource,
    val createdAt: LocalDateTime,
    val createdByEmployeeId: String?,
    val supersedesId: Long?,
)
