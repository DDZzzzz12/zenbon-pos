package org.example.project.features.zBon.domain.models

import java.math.BigDecimal

/**
 * One `zbon_payment_summary` row: what closing [zBonId] took in one currency with one payment type. [paymentTypeId]
 * is column `payment_type_name`, which despite its name holds a `payment_type` id (a foreign key), not a name.
 * [amount] is at the column scale (4).
 */
data class ZBonPaymentSummaryRecord(
    val id: Long,
    val zBonId: Long,
    val paymentTypeId: Long,
    val currency: String,
    val amount: BigDecimal,
)
