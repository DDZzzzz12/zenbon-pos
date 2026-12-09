package org.example.project.features.timetracking.domain.models

import java.util.UUID

/** A cost center as stored in `cost_center`. */
data class CostCenterRecord(
    val id: UUID,
    val code: String,
    val name: String,
    val isActive: Boolean,
)
