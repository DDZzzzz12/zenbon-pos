package org.example.project.features.bill.domain.models

import kotlinx.datetime.LocalDateTime
import org.example.project.money.Decimal
import java.util.UUID

/**
 * A `bill_promotion` row: promotion [promotionId] (named [promotionName], joined from `promotion`) applied to bill
 * [billId] for [deductedAmount] (column scale 4) by [appliedBy]. [orderItemId] is the line an item-specific
 * promotion targets; null for a bill-wide one.
 */
data class BillPromotionRecord(
    val id: Long,
    val billId: Long,
    val promotionId: Long,
    val promotionName: String,
    val orderItemId: Long?,
    val deductedAmount: Decimal,
    val appliedBy: UUID,
    val appliedAt: LocalDateTime,
)
