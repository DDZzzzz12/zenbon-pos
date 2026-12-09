package org.example.project.features.salesinvoice.data.service

import kotlinx.datetime.LocalDateTime
import java.math.BigDecimal
import java.util.UUID

/**
 * A till clearing bill to write: a payment-only bill over [amount] that settles sales invoice [invoiceId], numbered
 * [billNumber] (already claimed), booked by [employeeId] at [at] on terminal [terminalId] into [original]'s table
 * session, paid with tender [paymentTypeId] in [currency].
 */
data class ClearingBill(
    val invoiceId: Long,
    val billNumber: String,
    val employeeId: UUID,
    val original: ClearingOriginal,
    val terminalId: Long,
    val paymentTypeId: Long,
    val amount: BigDecimal,
    val currency: String,
    val at: LocalDateTime,
)
