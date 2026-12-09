package org.example.project.features.promotion.domain.models

import kotlinx.datetime.LocalDateTime
import org.example.project.core.domain.enums.promotion.DiscountType
import org.example.project.core.domain.enums.promotion.PromotionScope
import org.example.project.money.Decimal

/** Every editable field of a promotion; `created_by` and `created_at` are fixed at creation. */
data class PromotionChange(
    val name: String,
    val description: String?,
    val discountType: DiscountType,
    val discountValue: Decimal,
    val scope: PromotionScope,
    val targetProductId: Long?,
    val isMultiUse: Boolean,
    val combinable: Boolean,
    val validFrom: LocalDateTime,
    val validUntil: LocalDateTime?,
    val isActive: Boolean,
)
