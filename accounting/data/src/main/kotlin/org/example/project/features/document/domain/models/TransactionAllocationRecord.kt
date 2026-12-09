package org.example.project.features.document.domain.models

import java.math.BigDecimal

/**
 * One `payment_allocation` row booked against a statement entry, as the reversal sweep reads it: which entry
 * it settles from ([bankTransactionId]), which target it settles ([targetKind] with exactly the matching id
 * set) and the [amount] at scale 4.
 */
data class TransactionAllocationRecord(
    val id: Long,
    val bankTransactionId: Long,
    val targetKind: String,
    val invoiceId: Long?,
    val salesInvoiceId: Long?,
    val contractInstalmentId: Long?,
    val amount: BigDecimal,
)
