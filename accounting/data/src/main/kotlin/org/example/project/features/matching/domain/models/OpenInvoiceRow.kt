package org.example.project.features.matching.domain.models

import kotlinx.datetime.LocalDateTime
import java.math.BigDecimal

/**
 * One open incoming invoice as the match ladder reads it: still owed (the residual cascade above zero) and not
 * paid by us. The three amounts are the columns as stored; [openAmount] null means no residual has been computed
 * yet, which is not zero, so a reader coalesces `openAmount ?: amountDue ?: taxInclusiveTotal`.
 */
data class OpenInvoiceRow(
    val id: Long,
    val invoiceNumber: String?,
    val paymentReference: String?,
    val supplierId: Long?,
    val issueDate: LocalDateTime?,
    val dueDate: LocalDateTime?,
    val openAmount: BigDecimal?,
    val amountDue: BigDecimal?,
    val taxInclusiveTotal: BigDecimal?,
)
