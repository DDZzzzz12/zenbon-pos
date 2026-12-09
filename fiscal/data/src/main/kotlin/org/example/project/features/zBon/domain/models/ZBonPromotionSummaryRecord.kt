package org.example.project.features.zBon.domain.models

import kotlinx.datetime.LocalDateTime
import java.math.BigDecimal

/**
 * One `zbon_promotion_summary` row: how often closing [zBonId] granted one promotion and what it deducted in total.
 * [promotionId] is a bare id, not a foreign key: the row keeps the promotion's [promotionName] and [discountType]
 * (the enum name) as they were at closing time. [totalDeducted] is at the column scale (4).
 */
data class ZBonPromotionSummaryRecord(
    val id: Long,
    val zBonId: Long,
    val promotionId: Long,
    val promotionName: String,
    val discountType: String,
    val timesApplied: Int,
    val totalDeducted: BigDecimal,
    val createdAt: LocalDateTime,
)
