package org.example.project.features.payment.domain.models

import kotlinx.datetime.LocalDateTime

/**
 * A `payment_type` row as the repository reads it; everything that lists or edits payment
 * types works on this record.
 */
data class PaymentTypeRecord(
    val id: Long,
    val name: String,
    val enName: String?,
    val chName: String?,
    val isCash: Boolean,
    val isVoucher: Boolean,
    val createsReceivable: Boolean,
    val isActive: Boolean,
    val updatedAt: LocalDateTime,
)
