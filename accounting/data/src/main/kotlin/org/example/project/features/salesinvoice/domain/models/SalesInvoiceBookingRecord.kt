package org.example.project.features.salesinvoice.domain.models

import kotlinx.datetime.LocalDateTime

/** The one `sales_invoice_booking` row of an invoice (`sales_invoice_booking_invoice_unique`): our booking decisions. */
data class SalesInvoiceBookingRecord(
    val id: Long,
    val salesInvoiceId: Long,
    val bpAccountNo: String?,
    val revenueAccountNo: String?,
    val buCode: String?,
    val costCenter: String?,
    val bookingText: String?,
    val postedAt: LocalDateTime?,
)
