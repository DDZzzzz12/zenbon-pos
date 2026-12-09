package org.example.project.testutils.seed.invoicing

import org.example.project.testutils.seed.decimal
import java.math.BigDecimal

/** A `sales_invoice_line` row read with plain SQL (TestDb twin of `TestSalesInvoiceLine`). */
@Suppress("LongParameterList") // one property per column, as the H2 test row had
data class SalesInvoiceLineRow(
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
) {
    companion object {
        /** The snapshot of one `sales_invoice_line` row as [org.example.project.testutils.seed.TestSql.rows] returns it. */
        fun of(r: Map<String, Any?>): SalesInvoiceLineRow =
            SalesInvoiceLineRow(
                id = longOf(r["id"])!!,
                salesInvoiceId = longOf(r["sales_invoice_id"])!!,
                lineNo = intOf(r["line_no"])!!,
                itemName = r["item_name"] as String,
                itemDescription = r["item_description"] as String?,
                quantity = r.decimal("quantity"),
                unitCode = r["unit_code"] as String,
                netUnitPrice = r.decimal("net_unit_price"),
                lineNetAmount = r.decimal("line_net_amount"),
                vatRate = r.decimal("vat_rate"),
                vatCategoryCode = r["vat_category_code"] as String,
                vatAmount = r.decimal("vat_amount"),
                lineGrossAmount = r.decimal("line_gross_amount"),
                grossUnitPrice = r.decimal("gross_unit_price"),
                sourceOrderItemId = longOf(r["source_order_item_id"]),
            )
    }
}
