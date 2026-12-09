package org.example.project.features.zBon.domain.models

import java.math.BigDecimal

/** An `employee_zbon_payment_breakdown` row to insert under employee summary [summaryId]. */
data class NewEmployeeZBonPaymentBreakdown(
    val summaryId: Long,
    val paymentTypeId: Long,
    val currency: String,
    val amount: BigDecimal,
)
