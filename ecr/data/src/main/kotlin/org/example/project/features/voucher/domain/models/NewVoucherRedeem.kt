package org.example.project.features.voucher.domain.models

import org.example.project.core.domain.models.setup.VoucherSourceType
import org.example.project.money.Decimal

/**
 * A redemption about to be recorded on payment [paymentId], as
 * [org.example.project.features.voucher.domain.repository.VoucherRedeemRepository.create] inserts it: not yet
 * in a Z-Bon, not reversed. [voucherId] is null for a voucher without a row here (an external one).
 */
data class NewVoucherRedeem(
    val voucherId: Long?,
    val paymentId: Long,
    val redeemAmount: Decimal,
    val voucherType: VoucherSourceType,
    val voucherNumber: String,
)
