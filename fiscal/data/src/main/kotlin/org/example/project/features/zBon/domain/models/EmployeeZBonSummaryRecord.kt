package org.example.project.features.zBon.domain.models

import kotlinx.datetime.LocalDateTime
import java.math.BigDecimal
import java.util.UUID

/**
 * One `employee_zbon_summary` row: one employee's tips and revenue in closing [zBonId] (column `z_bon_id`, not
 * `zbon_id`). Amounts are at the column scale (4).
 */
data class EmployeeZBonSummaryRecord(
    val id: Long,
    val zBonId: Long,
    val employeeId: UUID,
    val tips: BigDecimal,
    val totalRevenue: BigDecimal,
    val createdAt: LocalDateTime,
)
