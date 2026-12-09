package org.example.project.features.bill.mapper

import kotlinx.datetime.LocalDateTime
import org.example.project.core.domain.models.setup.VoucherSourceType
import java.math.BigDecimal

/**
 * One voucher redemption on a [BillView]'s payment [paymentId] (scale 2); [remainingValue] is the voucher's balance,
 * null for a redemption without a voucher row.
 */
data class BillRedeemView(
    val id: Long,
    val voucherNumber: String,
    val voucherSource: VoucherSourceType,
    val redeemAmount: BigDecimal,
    val remainingValue: BigDecimal?,
    val redeemedAt: LocalDateTime,
    val billId: Long,
    val paymentId: Long,
)
