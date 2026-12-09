package org.example.project.features.timetracking.domain.repository

import org.example.project.features.timetracking.domain.models.WageTypeRecord
import java.util.UUID

interface WageTypeRepository {
    fun findAll(): List<WageTypeRecord>

    fun findById(id: UUID): WageTypeRecord?

    fun findByCode(code: Int): WageTypeRecord?

    fun findDefault(): WageTypeRecord?

    fun create(
        code: Int,
        name: String,
        description: String?,
        isDefault: Boolean,
    ): WageTypeRecord

    fun update(
        id: UUID,
        code: Int?,
        name: String?,
        description: String?,
        isDefault: Boolean?,
    ): WageTypeRecord?

    fun delete(id: UUID): Boolean
}
