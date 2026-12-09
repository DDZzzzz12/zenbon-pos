package org.example.project.features.voucher.domain.models

import kotlinx.datetime.LocalDateTime
import org.example.project.core.domain.enums.voucher.VoucherInvalidationSource
import org.example.project.core.domain.enums.voucher.VoucherStatus
import org.example.project.money.Decimal
import java.util.UUID

/**
 * One `voucher` row, with the employee who issued it: the employee of the line's order, else of the bill
 * the line was paid on, else of the bill it was duplicated from; null when the line has none of the three.
 * Money is at the column's scale 2.
 */
data class VoucherRecord(
    val id: Long,
    val orderItemId: Long,
    val voucherNumber: String,
    val originalValue: Decimal,
    val remainingValue: Decimal,
    val createdAt: LocalDateTime,
    val fullyRedeemedAt: LocalDateTime?,
    val zBonId: Long?,
    val status: VoucherStatus,
    val invalidationReason: String?,
    val invalidatedAt: LocalDateTime?,
    val invalidationSource: VoucherInvalidationSource?,
    val employeeId: UUID?,
) {
    /** No balance left, compared numerically (`0.00` and `0` are both zero). */
    val isFullyRedeemed: Boolean get() = remainingValue.compareTo(Decimal.ZERO) == 0

    /** What has been taken off the voucher so far. */
    val totalRedeemed: Decimal get() = originalValue - remainingValue
}
