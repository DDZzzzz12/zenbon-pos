package org.example.project.features.bill.domain.models

import kotlinx.datetime.LocalDateTime
import org.example.project.money.Decimal
import java.util.UUID

/**
 * A `bill_promotion` row to insert: promotion [promotionId] applied to bill [billId] (to line [orderItemId] for an
 * item-specific one) by [appliedBy], deducting [deductedAmount].
 */
data class NewBillPromotion(
    val billId: Long,
    val promotionId: Long,
    val orderItemId: Long?,
    val deductedAmount: Decimal,
    val appliedBy: UUID,
    val appliedAt: LocalDateTime,
)
