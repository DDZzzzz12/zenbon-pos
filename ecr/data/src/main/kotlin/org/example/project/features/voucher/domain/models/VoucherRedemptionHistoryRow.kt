package org.example.project.features.voucher.domain.models

import kotlinx.datetime.LocalDateTime
import org.example.project.money.Decimal
import java.util.UUID

/** One redemption of a voucher, with the bill it paid and that bill's employee. */
data class VoucherRedemptionHistoryRow(
    val id: Long,
    val redeemAmount: Decimal,
    val redeemedAt: LocalDateTime,
    val billNumber: String,
    val employeeId: UUID,
)
