package org.example.project.features.document.domain.repository

import java.math.BigDecimal

/** An invoice line to write (EN 16931 BG-25). */
data class InvoiceLineRow(
    val lineId: String,
    val itemName: String,
    val quantity: BigDecimal,
    val unitCode: String,
    val netUnitPrice: BigDecimal,
    val lineNetAmount: BigDecimal,
    val vatCategoryCode: String,
    val vatRate: BigDecimal,
    val itemDescription: String? = null,
    val sellerItemId: String? = null,
    val buyerItemId: String? = null,
    val itemStandardId: String? = null,
)
