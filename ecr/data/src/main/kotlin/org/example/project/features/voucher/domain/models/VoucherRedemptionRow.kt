package org.example.project.features.voucher.domain.models

import kotlinx.datetime.LocalDateTime
import org.example.project.money.Decimal
import java.util.UUID

/**
 * One redemption in a date range: the bill it paid and that bill's employee, the voucher's values (null
 * for a legacy redemption without a voucher row) and, once reversed, the Storno bill and its reason.
 */
data class VoucherRedemptionRow(
    val id: Long,
    val voucherNumber: String,
    val redeemAmount: Decimal,
    val redeemedAt: LocalDateTime,
    val originalValue: Decimal?,
    val remainingValue: Decimal?,
    val billNumber: String,
    val employeeId: UUID,
    val reversedByBillNumber: String?,
    val reversalReason: String?,
)
