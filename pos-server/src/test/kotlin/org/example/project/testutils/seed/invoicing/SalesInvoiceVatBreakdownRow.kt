package org.example.project.testutils.seed.invoicing

import org.example.project.testutils.seed.decimal
import java.math.BigDecimal

/** A `sales_invoice_vat_breakdown` row read with plain SQL (TestDb twin of `TestSalesInvoiceVatBreakdown`). */
@Suppress("LongParameterList") // one property per column, as the H2 test row had
data class SalesInvoiceVatBreakdownRow(
    val id: Long,
    val salesInvoiceId: Long,
    val vatCategoryCode: String,
    val vatRate: BigDecimal,
    val taxableAmount: BigDecimal,
    val vatAmount: BigDecimal,
    val exemptionReasonText: String?,
) {
    companion object {
        /** The snapshot of one `sales_invoice_vat_breakdown` row as [org.example.project.testutils.seed.TestSql.rows] returns it. */
        fun of(r: Map<String, Any?>): SalesInvoiceVatBreakdownRow =
            SalesInvoiceVatBreakdownRow(
                id = longOf(r["id"])!!,
                salesInvoiceId = longOf(r["sales_invoice_id"])!!,
                vatCategoryCode = r["vat_category_code"] as String,
                vatRate = r.decimal("vat_rate"),
                taxableAmount = r.decimal("taxable_amount"),
                vatAmount = r.decimal("vat_amount"),
                exemptionReasonText = r["exemption_reason_text"] as String?,
            )
    }
}
