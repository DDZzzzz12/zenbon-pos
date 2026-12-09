package org.example.project.features.promotion.domain.models

import org.example.project.money.Decimal

/** How often a promotion was applied to a bill and the exact sum it deducted. */
data class PromotionUsage(
    val timesUsed: Long,
    val totalDeducted: Decimal,
)
