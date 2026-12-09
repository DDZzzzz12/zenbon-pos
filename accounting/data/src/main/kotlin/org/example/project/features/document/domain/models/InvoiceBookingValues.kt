package org.example.project.features.document.domain.models

import kotlinx.datetime.LocalDateTime
import java.math.BigDecimal

/**
 * The ten value columns of one `invoice_booking` row, as [InvoiceBookingChange.applyTo] computes them and
 * `InvoiceRecordRepository.upsertBooking` writes them (all ten, on insert and on update).
 */
data class InvoiceBookingValues(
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
