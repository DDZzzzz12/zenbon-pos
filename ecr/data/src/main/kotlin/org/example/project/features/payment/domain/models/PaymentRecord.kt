package org.example.project.features.payment.domain.models

import kotlinx.datetime.LocalDateTime
import org.example.project.core.domain.enums.bill.PaymentStatus
import org.example.project.money.Decimal

/**
 * A `payment` row with its payment type's names and flags (joined from `payment_type`); [amount] at the column
 * scale (4). A payment a Storno refunded carries the Storno Beleg in [refundedBillId] and is signed negative on it.
 * [createsReceivable] is frozen from the type at the sale, never read live.
 */
data class PaymentRecord(
    val id: Long,
    val billId: Long,
    val paymentTypeId: Long,
    val paymentTypeName: String,
    val paymentTypeEn: String?,
    val paymentTypeCh: String?,
    val isVoucher: Boolean,
    val isCash: Boolean,
    val amount: Decimal,
    val paymentStatus: PaymentStatus,
    val paymentTime: LocalDateTime,
    val refundedBillId: Long?,
    val refundTime: LocalDateTime?,
    val currency: String,
    val createsReceivable: Boolean,
    val transactionId: String?,
)
