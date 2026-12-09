package org.example.project.testutils.seed.invoicing

import org.example.project.testutils.seed.TestDbScope
import org.example.project.testutils.seed.decimal
import java.math.BigDecimal

/** One `bill_vat_detail` row with its VAT's stored rate (a fraction, `0.1900`): the entity's `vatDetails` + `vat.vatRate`. */
data class BillVatRow(
    val id: Long,
    val vatRate: BigDecimal,
    val netAmount: BigDecimal,
    val vatAmount: BigDecimal,
    val totalAmount: BigDecimal,
)

/** Bill [billId]'s VAT rows in id order, read with plain SQL (step 5 S4j). */
fun TestDbScope.billVatRows(billId: Long): List<BillVatRow> =
    sql
        .rows(
            "SELECT d.id, v.vat_rate, d.net_amount, d.vat_amount, d.total_amount FROM bill_vat_detail d JOIN vat v ON v.id = d.vat_id " +
                "WHERE d.bill_id = ? ORDER BY d.id",
            billId,
        ).map {
            BillVatRow(
                id = (it["id"] as Number).toLong(),
                vatRate = it.decimal("vat_rate"),
                netAmount = it.decimal("net_amount"),
                vatAmount = it.decimal("vat_amount"),
                totalAmount = it.decimal("total_amount"),
            )
        }

/** Adds [delta] to the total of bill [billId]'s only VAT row (the H2 tests' tampering `row.totalAmount += …`). */
fun TestDbScope.tamperSingleBillVatTotal(
    billId: Long,
    delta: BigDecimal,
) {
    val row = billVatRows(billId).single()
    seed.rows.update("bill_vat_detail", mapOf("total_amount" to row.totalAmount + delta), mapOf("id" to row.id))
}
