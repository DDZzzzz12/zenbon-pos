package org.example.project.features.customexport.domain.models

import kotlinx.datetime.LocalDateTime

/** A saved custom export with its chosen columns, in `position` order. Plain data; see `ExportDefinitionTable`. */
data class ExportDefinitionRecord(
    val id: Long,
    val shopId: Long,
    val name: String,
    val subjectKey: String,
    val createdByEmployeeId: String?,
    val dateFrom: LocalDateTime?,
    val dateTo: LocalDateTime?,
    /** JSON-encoded list of toggle keys, or null when none is switched on. */
    val enabledToggles: String?,
    val createdAt: LocalDateTime,
    val updatedAt: LocalDateTime?,
    val fields: List<ExportDefinitionFieldRecord>,
)
