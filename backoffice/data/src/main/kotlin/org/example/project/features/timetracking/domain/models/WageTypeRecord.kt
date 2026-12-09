package org.example.project.features.timetracking.domain.models

import java.util.UUID

/** A wage type row, as the repository returns it. */
data class WageTypeRecord(
    val id: UUID,
    val code: Int,
    val name: String,
    val description: String?,
    val isDefault: Boolean,
)
