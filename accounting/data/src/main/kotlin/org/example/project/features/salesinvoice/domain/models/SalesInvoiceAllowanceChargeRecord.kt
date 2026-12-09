package org.example.project.features.salesinvoice.domain.models

import java.math.BigDecimal

/**
 * A `sales_invoice_allowance_charge` row (BG-20/BG-21); money at scale 4, [vatRate] and [percentage] in percent
 * units at scale 2. [billPromotionId] is the `bill_promotion` row a from-bill allowance came from.
 */
data class SalesInvoiceAllowanceChargeRecord(
    val id: Long,
    val salesInvoiceId: Long,
    val position: Int,
    val isCharge: Boolean,
    val amount: BigDecimal,
    val baseAmount: BigDecimal?,
    val percentage: BigDecimal?,
    val vatCategoryCode: String,
    val vatRate: BigDecimal,
    val vatAmount: BigDecimal,
    val grossAmount: BigDecimal,
    val reasonText: String?,
    val reasonCode: String?,
    val billPromotionId: Long?,
)
