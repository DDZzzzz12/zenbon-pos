package org.example.project.features.salesinvoice.domain.models

import java.math.BigDecimal

/** One document-level allowance or charge of a [NewSalesInvoice]; [position] is unique per invoice. */
data class NewSalesInvoiceAllowance(
    val position: Int,
    val isCharge: Boolean,
    val amount: BigDecimal,
    val vatCategoryCode: String,
    val vatRate: BigDecimal,
    val vatAmount: BigDecimal,
    val grossAmount: BigDecimal,
    val baseAmount: BigDecimal? = null,
    val percentage: BigDecimal? = null,
    val reasonText: String? = null,
    val reasonCode: String? = null,
    val billPromotionId: Long? = null,
)
