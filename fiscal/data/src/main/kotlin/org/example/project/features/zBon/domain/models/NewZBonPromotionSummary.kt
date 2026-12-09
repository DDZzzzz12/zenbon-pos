package org.example.project.features.zBon.domain.models

import kotlinx.datetime.LocalDateTime
import java.math.BigDecimal

/** A `zbon_promotion_summary` row to insert; every column is written (the two column defaults are never relied on). */
data class NewZBonPromotionSummary(
    val zBonId: Long,
    val promotionId: Long,
    val promotionName: String,
    val discountType: String,
    val timesApplied: Int,
    val totalDeducted: BigDecimal,
    val createdAt: LocalDateTime,
)
