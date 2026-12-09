package org.example.project.features.document.domain.models

import java.math.BigDecimal

/** One `invoice_line` row (EN 16931 BG-25), every column. Amounts at scale 4, [vatRate] at scale 2 (percent units). */
data class InvoiceLineRecord(
    val id: Long,
    val invoiceId: Long,
    val lineId: String,
    val itemName: String,
    val itemDescription: String?,
    val quantity: BigDecimal,
    val unitCode: String,
    val netUnitPrice: BigDecimal,
    val lineNetAmount: BigDecimal,
    val vatCategoryCode: String,
    val vatRate: BigDecimal,
    val sellerItemId: String?,
    val buyerItemId: String?,
    val itemStandardId: String?,
)
