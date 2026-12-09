package org.example.project.features.bill.mapper

import kotlinx.datetime.LocalDateTime
import org.example.project.core.domain.enums.bill.PaymentStatus
import java.math.BigDecimal

/** One payment row of a [BillView], with its payment type's names; [billId] is the bill it was paid on. */
data class BillPaymentView(
    val id: Long,
    val billId: Long,
    val amount: BigDecimal,
    val paymentTypeId: Long,
    val paymentTypeName: String,
    val paymentTypeEn: String?,
    val paymentTypeCh: String?,
    val paymentTime: LocalDateTime,
    val paymentStatus: PaymentStatus,
    val createsReceivable: Boolean,
)
