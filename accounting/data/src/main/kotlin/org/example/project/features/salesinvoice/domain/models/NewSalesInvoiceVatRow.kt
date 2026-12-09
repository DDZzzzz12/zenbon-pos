package org.example.project.features.salesinvoice.domain.models

import java.math.BigDecimal

/** One BG-23 row of a [NewSalesInvoice]; [vatRate] in percent units. */
data class NewSalesInvoiceVatRow(
    val vatCategoryCode: String,
    val vatRate: BigDecimal,
    val taxableAmount: BigDecimal,
    val vatAmount: BigDecimal,
    val exemptionReasonText: String? = null,
)
