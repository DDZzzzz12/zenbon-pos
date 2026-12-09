package org.example.project.utils.builder

import java.math.BigDecimal

/**
 * One payment of a Kassenbeleg. [amount] is the stored, positive tender; a [refunded] payment (one a Storno stamped
 * with its `refunded_bill_id`) is signed negative. A voucher redemption ([isVoucher]) is a negative 5th-bucket line,
 * never a payment entry; every other payment is accumulated as Bar ([isCash]) or Unbar per [currency].
 */
data class KassenbelegPayment(
    val amount: BigDecimal,
    val refunded: Boolean,
    val isVoucher: Boolean,
    val isCash: Boolean,
    val currency: String,
)
