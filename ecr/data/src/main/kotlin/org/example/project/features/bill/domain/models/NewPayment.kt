package org.example.project.features.bill.domain.models

import kotlinx.datetime.LocalDateTime
import org.example.project.core.domain.enums.bill.PaymentStatus
import org.example.project.money.Decimal

/**
 * A `payment` row to insert on bill [billId]. [createsReceivable] is frozen from the payment type at booking time and
 * never read live (slice 4c, spec §3.2).
 */
data class NewPayment(
    val billId: Long,
    val paymentTypeId: Long,
    val amount: Decimal,
    val status: PaymentStatus,
    val paymentTime: LocalDateTime,
    val currency: String,
    val createsReceivable: Boolean,
)
