package org.example.project.features.table.domain.models

import org.example.project.core.domain.enums.rTable.TableStatus

/** Table list filters; a null field does not filter. Inactive (soft-deleted) tables only with [includeInactive]. */
data class RTableFilter(
    val status: TableStatus? = null,
    val locationTypeId: Long? = null,
    val includeInactive: Boolean = false,
)
