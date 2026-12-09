package org.example.project.features.salesinvoice.domain.models

import java.math.BigDecimal

/** One line of a [NewSalesInvoice]; [vatRate] in percent units. */
data class NewSalesInvoiceLine(
    val lineNo: Int,
    val itemName: String,
    val quantity: BigDecimal,
    val netUnitPrice: BigDecimal,
    val lineNetAmount: BigDecimal,
    val vatRate: BigDecimal,
    val vatAmount: BigDecimal,
    val lineGrossAmount: BigDecimal,
    val grossUnitPrice: BigDecimal,
    val unitCode: String = "C62",
    val vatCategoryCode: String = "S",
    val itemDescription: String? = null,
    val sourceOrderItemId: Long? = null,
)
