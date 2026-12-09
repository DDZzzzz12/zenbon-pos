package org.example.project.features.document.domain.models

import java.math.BigDecimal

/**
 * One `invoice_vat_breakdown` row (EN 16931 BG-23), every column. Amounts at scale 4, [vatRate] at scale 2
 * (percent units). [description] is the per-row DATEV booking-text override, not an EN 16931 term.
 */
data class InvoiceVatBreakdownRecord(
    val id: Long,
    val invoiceId: Long,
    val vatCategoryCode: String,
    val vatRate: BigDecimal,
    val taxableAmount: BigDecimal,
    val vatAmount: BigDecimal,
    val exemptionReasonCode: String?,
    val exemptionReasonText: String?,
    val description: String?,
)
