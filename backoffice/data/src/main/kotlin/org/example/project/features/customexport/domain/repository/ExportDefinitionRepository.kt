package org.example.project.features.customexport.domain.repository

import org.example.project.features.customexport.domain.models.ExportDefinitionRecord
import org.example.project.features.customexport.domain.models.NewExportDefinition

/** Saved custom exports. Never opens a transaction; callers run it inside their own. */
interface ExportDefinitionRepository {
    /** The shop's definitions ordered by name, id; every record's fields in position order. */
    fun listForShop(shopId: Long): List<ExportDefinitionRecord>

    fun findById(id: Long): ExportDefinitionRecord?

    fun create(new: NewExportDefinition): ExportDefinitionRecord

    /** Replaces header and fields and stamps `updated_at`; null when [id] is unknown. */
    fun update(
        id: Long,
        change: NewExportDefinition,
    ): ExportDefinitionRecord?

    /** True when a definition went; its fields go with it. */
    fun delete(id: Long): Boolean
}
