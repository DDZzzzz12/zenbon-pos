package org.example.project.features.document.domain.models

import java.math.BigDecimal

/**
 * One `invoice_allowance_charge` row (EN 16931 BG-20 allowance / BG-21 charge), every column. Amounts at
 * scale 4, [percentage] and [vatRate] at scale 2 (percent units).
 */
data class InvoiceAllowanceChargeRecord(
    val id: Long,
    val invoiceId: Long,
    val isCharge: Boolean,
    val amount: BigDecimal,
    val baseAmount: BigDecimal?,
    val percentage: BigDecimal?,
    val reasonCode: String?,
    val reasonText: String?,
    val vatCategoryCode: String,
    val vatRate: BigDecimal,
)
