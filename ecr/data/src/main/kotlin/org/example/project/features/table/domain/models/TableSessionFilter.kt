package org.example.project.features.table.domain.models

import kotlinx.datetime.LocalDateTime
import java.util.UUID

/**
 * Session list filters; a null field does not filter. The start-time window is inclusive on both ends, and
 * [endDate] applies only together with [startDate].
 */
data class TableSessionFilter(
    val tableId: Long? = null,
    val employeeId: UUID? = null,
    val completed: Boolean? = null,
    val startDate: LocalDateTime? = null,
    val endDate: LocalDateTime? = null,
)
