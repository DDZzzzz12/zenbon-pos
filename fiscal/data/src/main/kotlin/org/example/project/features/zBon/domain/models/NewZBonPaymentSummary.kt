package org.example.project.features.zBon.domain.models

import java.math.BigDecimal

/** A `zbon_payment_summary` row to insert; [paymentTypeId] is written to column `payment_type_name` (a `payment_type` id). */
data class NewZBonPaymentSummary(
    val zBonId: Long,
    val paymentTypeId: Long,
    val currency: String,
    val amount: BigDecimal,
)
