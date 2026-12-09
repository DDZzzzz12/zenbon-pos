package org.example.project.features.product.domain.models

import kotlinx.datetime.LocalDateTime

/** A `choice_group` row as the repository reads it. A soft-deleted group keeps its row with [isActive] false. */
data class ChoiceGroupRecord(
    val id: Int,
    val name: String,
    val enName: String?,
    val chName: String?,
    val minSelections: Int,
    val maxSelections: Int,
    val isActive: Boolean,
    val updatedAt: LocalDateTime,
)
