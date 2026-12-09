package org.example.project.features.customexport.domain.models

/** One chosen column of a saved export. */
data class ExportDefinitionFieldRecord(
    val fieldKey: String,
    val position: Int,
    val heading: String,
)
