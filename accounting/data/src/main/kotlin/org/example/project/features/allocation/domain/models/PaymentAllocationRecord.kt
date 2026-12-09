package org.example.project.features.allocation.domain.models

import kotlinx.datetime.LocalDateTime
import java.math.BigDecimal

/**
 * One stored `payment_allocation` row, every column, foreign keys as ids. Money at the stored scale (4).
 *
 * [sourceKind], [targetKind] and [matchedBy] are the stored enum names (`AllocationSourceKind`,
 * `AllocationTargetKind`, `AllocationMatchedBy`); only the id belonging to the declared kinds is set.
 */
data class PaymentAllocationRecord(
    val id: Long,
    val sourceKind: String,
    val bankTransactionId: Long?,
    val kassenbuchHeaderId: Long?,
    val billId: Long?,
    val targetKind: String,
    val invoiceId: Long?,
    val salesInvoiceId: Long?,
    val contractInstalmentId: Long?,
    val counterKassenbuchHeaderId: Long?,
    val counterBankAccountId: Long?,
    val amount: BigDecimal,
    val accountNo: String?,
    val bookingText: String?,
    val matchedBy: String,
    val matchedSignal: String?,
    val ruleId: Long?,
    val confidence: BigDecimal?,
    val note: String?,
    val createdAt: LocalDateTime,
    val createdBy: String?,
)
