package org.example.project.features.salesinvoice.domain.models

import java.math.BigDecimal

/** A `sales_invoice_line` row; money at scale 4, [vatRate] in percent units at scale 2 (`19.00`). */
data class SalesInvoiceLineRecord(
    val id: Long,
    val salesInvoiceId: Long,
    val lineNo: Int,
    val itemName: String,
    val itemDescription: String?,
    val quantity: BigDecimal,
    val unitCode: String,
    val netUnitPrice: BigDecimal,
    val lineNetAmount: BigDecimal,
    val vatRate: BigDecimal,
    val vatCategoryCode: String,
    val vatAmount: BigDecimal,
    val lineGrossAmount: BigDecimal,
    val grossUnitPrice: BigDecimal,
    val sourceOrderItemId: Long?,
)
