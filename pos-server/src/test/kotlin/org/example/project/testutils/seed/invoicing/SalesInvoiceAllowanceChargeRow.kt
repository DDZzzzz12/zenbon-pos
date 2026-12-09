package org.example.project.testutils.seed.invoicing

import org.example.project.testutils.seed.bool
import org.example.project.testutils.seed.decimal
import org.example.project.testutils.seed.decimalOrNull
import java.math.BigDecimal

/** A `sales_invoice_allowance_charge` row read with plain SQL (TestDb twin of `TestSalesInvoiceAllowanceCharge`). */
@Suppress("LongParameterList") // one property per column, as the H2 test row had
data class SalesInvoiceAllowanceChargeRow(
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
) {
    companion object {
        /** The snapshot of one `sales_invoice_allowance_charge` row as [org.example.project.testutils.seed.TestSql.rows] returns it. */
        fun of(r: Map<String, Any?>): SalesInvoiceAllowanceChargeRow =
            SalesInvoiceAllowanceChargeRow(
                id = longOf(r["id"])!!,
                salesInvoiceId = longOf(r["sales_invoice_id"])!!,
                position = intOf(r["position"])!!,
                isCharge = r.bool("is_charge"),
                amount = r.decimal("amount"),
                baseAmount = r.decimalOrNull("base_amount"),
                percentage = r.decimalOrNull("percentage"),
                vatCategoryCode = r["vat_category_code"] as String,
                vatRate = r.decimal("vat_rate"),
                vatAmount = r.decimal("vat_amount"),
                grossAmount = r.decimal("gross_amount"),
                reasonText = r["reason_text"] as String?,
                reasonCode = r["reason_code"] as String?,
                billPromotionId = longOf(r["bill_promotion_id"]),
            )
    }
}
