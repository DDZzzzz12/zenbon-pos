package org.example.project.features.document.domain.models

import kotlinx.datetime.LocalDateTime
import java.math.BigDecimal

/**
 * One `invoice_booking` row, every column: our own bookkeeping decisions about an invoice, kept apart from
 * the supplier-asserted `invoice` header. At most one per invoice (`idx_invoice_booking_invoice_id`).
 * [costAmount] at scale 4.
 */
data class InvoiceBookingRecord(
    val id: Long,
    val invoiceId: Long,
    val accountNo: String?,
    val bpAccountNo: String?,
    val buCode: String?,
    val bookingText: String?,
    val costCategoryId: String?,
    val costCategoryId2: String?,
    val costAmount: BigDecimal?,
    val typeOfReceivable: String?,
    val paymentDunningBlock: Boolean,
    val paidAt: LocalDateTime?,
)
