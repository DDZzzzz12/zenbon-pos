package org.example.project.features.bill.domain.models

import org.example.project.money.Decimal

/**
 * One promotion granted on a bill the Z-Bon closing counts: `bill_promotion` row [billPromotionId] of promotion
 * [promotionId], with the promotion's [promotionName] and [discountType] (the `DiscountType` name `promotion` stores)
 * read from `promotion` as the closing's grouping does, and the [deductedAmount] at column scale 4.
 */
data class ClosingPromotionRow(
    val billPromotionId: Long,
    val promotionId: Long,
    val promotionName: String,
    val discountType: String,
    val deductedAmount: Decimal,
)
