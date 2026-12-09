package org.example.project.features.product.domain.models

/** Every editable field of a choice group, as a create or a full update writes it; `updated_at` is stamped by the repository. */
data class ChoiceGroupChange(
    val name: String,
    val enName: String?,
    val chName: String?,
    val minSelections: Int,
    val maxSelections: Int,
    val isActive: Boolean,
)
