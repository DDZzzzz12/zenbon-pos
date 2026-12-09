package org.example.project.features.table.domain.models

/** A partial update of a location type: a `null` field is left unchanged. */
data class LocationTypeChange(
    val name: String?,
    val englishName: String?,
    val chineseName: String?,
    val isVirtual: Boolean?,
    val isTakeaway: Boolean?,
    val sortOrder: Int?,
)
