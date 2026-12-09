package org.example.project.features.table.domain.models

/** The values of a location type to insert; the repository stamps the timestamps. */
data class NewLocationType(
    val name: String,
    val englishName: String,
    val chineseName: String,
    val isVirtual: Boolean,
    val isTakeaway: Boolean,
    val sortOrder: Int,
    val isSystem: Boolean = false,
)
