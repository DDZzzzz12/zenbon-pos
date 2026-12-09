package org.example.project.features.zBon.domain.models

import java.math.BigDecimal

/**
 * One `employee_zbon_payment_breakdown` row: what one employee of a closing took in one currency with one payment type.
 * [summaryId] is column `employee_zbon_summary_id`; [amount] is at the column scale (4).
 */
data class EmployeeZBonPaymentBreakdownRecord(
    val id: Long,
    val summaryId: Long,
    val paymentTypeId: Long,
    val currency: String,
    val amount: BigDecimal,
)
