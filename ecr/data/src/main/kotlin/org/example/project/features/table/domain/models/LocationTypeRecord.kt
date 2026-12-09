package org.example.project.features.table.domain.models

import kotlinx.datetime.LocalDateTime

/** A `location_types` row as the repository reads it. */
data class LocationTypeRecord(
    val id: Long,
    val name: String,
    val englishName: String,
    val chineseName: String,
    val isVirtual: Boolean,
    val isTakeaway: Boolean,
    val sortOrder: Int,
    val isSystem: Boolean,
    val createdAt: LocalDateTime,
    val updatedAt: LocalDateTime,
)
