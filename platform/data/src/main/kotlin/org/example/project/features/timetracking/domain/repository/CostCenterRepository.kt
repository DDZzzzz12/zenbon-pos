package org.example.project.features.timetracking.domain.repository

import org.example.project.features.timetracking.domain.models.CostCenterRecord
import java.util.UUID

interface CostCenterRepository {
    /** Ordered by code. */
    fun findAll(includeInactive: Boolean = false): List<CostCenterRecord>

    fun findById(id: UUID): CostCenterRecord?

    /** Case-sensitive. */
    fun findByCode(code: String): CostCenterRecord?

    fun create(
        code: String,
        name: String,
        isActive: Boolean,
    ): CostCenterRecord

    /** Partial update: null leaves a field unchanged. Returns null for an unknown id. */
    fun update(
        id: UUID,
        code: String?,
        name: String?,
        isActive: Boolean?,
    ): CostCenterRecord?

    /** False for an unknown id; deleting a referenced center raises the foreign key error. */
    fun delete(id: UUID): Boolean
}
