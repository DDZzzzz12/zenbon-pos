package org.example.project.testutils.seed.invoicing

import kotlinx.datetime.LocalDateTime

/** A `sales_invoice_booking` row read with plain SQL (TestDb twin of `TestSalesInvoiceBooking`). */
@Suppress("LongParameterList") // one property per column, as the H2 test row had
data class SalesInvoiceBookingRow(
    val id: Long,
    val salesInvoiceId: Long,
    val bpAccountNo: String?,
    val revenueAccountNo: String?,
    val buCode: String?,
    val costCenter: String?,
    val bookingText: String?,
    val postedAt: LocalDateTime?,
) {
    companion object {
        /** The snapshot of one `sales_invoice_booking` row as [org.example.project.testutils.seed.TestSql.rows] returns it. */
        fun of(r: Map<String, Any?>): SalesInvoiceBookingRow =
            SalesInvoiceBookingRow(
                id = longOf(r["id"])!!,
                salesInvoiceId = longOf(r["sales_invoice_id"])!!,
                bpAccountNo = r["bp_account_no"] as String?,
                revenueAccountNo = r["revenue_account_no"] as String?,
                buCode = r["bu_code"] as String?,
                costCenter = r["cost_center"] as String?,
                bookingText = r["booking_text"] as String?,
                postedAt = dateTimeOf(r["posted_at"]),
            )
    }
}
