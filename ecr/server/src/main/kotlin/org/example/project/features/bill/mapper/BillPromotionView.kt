package org.example.project.features.bill.mapper

import kotlinx.datetime.LocalDateTime
import java.math.BigDecimal

/** One promotion applied to a [BillView]; [appliedByNumber] is the applying employee's number. */
data class BillPromotionView(
    val id: Long,
    val promotionId: Long,
    val promotionName: String,
    val orderItemId: Long?,
    val deductedAmount: BigDecimal,
    val appliedByNumber: String,
    val appliedAt: LocalDateTime,
)
