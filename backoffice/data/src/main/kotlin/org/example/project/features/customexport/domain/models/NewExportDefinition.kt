package org.example.project.features.customexport.domain.models

import kotlinx.datetime.LocalDateTime

/** What a create or an update writes. On update [shopId] and [createdByEmployeeId] are ignored: they never change. */
data class NewExportDefinition(
    val shopId: Long,
    val name: String,
    val subjectKey: String,
    val createdByEmployeeId: String?,
    val dateFrom: LocalDateTime?,
    val dateTo: LocalDateTime?,
    val enabledToggles: String?,
    val fields: List<ExportDefinitionFieldRecord>,
)
