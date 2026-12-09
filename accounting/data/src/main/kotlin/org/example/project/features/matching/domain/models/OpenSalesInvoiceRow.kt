package org.example.project.features.matching.domain.models

import kotlinx.datetime.LocalDateTime
import java.math.BigDecimal

/**
 * One open outgoing invoice as the match ladder reads it: `ISSUED` and still owed (the residual cascade above
 * zero). [debtorId] is null for a one-off guest. The amounts are the columns as stored; [openAmount] null means
 * no residual has been computed yet, which is not zero.
 */
data class OpenSalesInvoiceRow(
    val id: Long,
    val invoiceNumber: String?,
    val paymentReference: String?,
    val debtorId: Long?,
    val issueDate: LocalDateTime,
    val dueDate: LocalDateTime?,
    val openAmount: BigDecimal?,
    val amountDue: BigDecimal?,
    val taxInclusiveTotal: BigDecimal?,
)
