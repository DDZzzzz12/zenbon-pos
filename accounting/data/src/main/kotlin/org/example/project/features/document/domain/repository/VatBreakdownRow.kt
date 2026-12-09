package org.example.project.features.document.domain.repository

import java.math.BigDecimal

/** A VAT breakdown row to write. Grouped so the call site cannot silently drop one. */
data class VatBreakdownRow(
    val vatCategoryCode: String,
    val vatRate: BigDecimal,
    val taxableAmount: BigDecimal,
    val vatAmount: BigDecimal,
    val exemptionReasonCode: String? = null,
    val exemptionReasonText: String? = null,
    /** Per-line DATEV booking text; see the column KDoc in `InvoiceVatBreakdownTable`. */
    val description: String? = null,
)
