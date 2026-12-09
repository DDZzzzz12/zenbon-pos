package org.example.project.features.voucher.domain.models

import org.example.project.money.Decimal

/**
 * A voucher just sold on order line [orderItemId], as [org.example.project.features.voucher.domain.repository.VoucherRepository.create]
 * inserts it: the remaining value starts at [originalValue], the status at the column default (`ACTIVE`).
 */
data class NewVoucher(
    val voucherNumber: String,
    val orderItemId: Long,
    val originalValue: Decimal,
)
