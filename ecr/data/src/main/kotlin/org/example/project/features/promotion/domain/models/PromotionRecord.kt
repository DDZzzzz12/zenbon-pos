package org.example.project.features.promotion.domain.models

import kotlinx.datetime.LocalDateTime
import org.example.project.core.domain.enums.promotion.DiscountType
import org.example.project.core.domain.enums.promotion.PromotionScope
import org.example.project.money.Decimal
import java.util.UUID

/**
 * A `promotion` row as the repository reads it, with the target product's name joined in; everything that lists or edits
 * promotions works on this record. [discountValue] has the column's scale four.
 */
data class PromotionRecord(
    val id: Long,
    val name: String,
    val description: String?,
    val discountType: DiscountType,
    val discountValue: Decimal,
    val scope: PromotionScope,
    val targetProductId: Long?,
    val targetProductName: String?,
    val isMultiUse: Boolean,
    val combinable: Boolean,
    val validFrom: LocalDateTime,
    val validUntil: LocalDateTime?,
    val isActive: Boolean,
    val createdBy: UUID,
    val createdAt: LocalDateTime,
)
