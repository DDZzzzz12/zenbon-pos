package org.example.project.features.zBon.domain.models

import kotlinx.datetime.LocalDateTime
import java.math.BigDecimal
import java.util.UUID

/** An `employee_zbon_summary` row to insert for closing [zBonId] (column `z_bon_id`). */
data class NewEmployeeZBonSummary(
    val zBonId: Long,
    val employeeId: UUID,
    val tips: BigDecimal,
    val totalRevenue: BigDecimal,
    val createdAt: LocalDateTime,
)
