package org.example.project.features.voucher.domain.models

import kotlinx.datetime.LocalDateTime
import org.example.project.core.domain.models.setup.VoucherSourceType
import org.example.project.money.Decimal

/**
 * One `voucher_redeem` row. [voucherId] is null for a redemption without a voucher row (an external
 * voucher, or a legacy one); [reversedByBillId] is the Storno bill that reversed it. Money at scale 2.
 */
data class VoucherRedeemRecord(
    val id: Long,
    val voucherId: Long?,
    val paymentId: Long,
    val redeemAmount: Decimal,
    val redeemedAt: LocalDateTime,
    val voucherType: VoucherSourceType,
    val voucherNumber: String,
    val zBonId: Long?,
    val reversedByBillId: Long?,
)
