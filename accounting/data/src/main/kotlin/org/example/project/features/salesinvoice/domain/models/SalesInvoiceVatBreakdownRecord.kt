package org.example.project.features.salesinvoice.domain.models

import java.math.BigDecimal

/** A `sales_invoice_vat_breakdown` row (BG-23); amounts at scale 4, [vatRate] in percent units at scale 2. */
data class SalesInvoiceVatBreakdownRecord(
    val id: Long,
    val salesInvoiceId: Long,
    val vatCategoryCode: String,
    val vatRate: BigDecimal,
    val taxableAmount: BigDecimal,
    val vatAmount: BigDecimal,
    val exemptionReasonText: String?,
)
