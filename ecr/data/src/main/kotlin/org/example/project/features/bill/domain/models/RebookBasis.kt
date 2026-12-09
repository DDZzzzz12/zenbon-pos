package org.example.project.features.bill.domain.models

import kotlinx.datetime.LocalDateTime
import org.example.project.core.domain.enums.bill.TipRecipient

/**
 * How a Zahlartwechsel's new bill departs from an ordinary sale; null for an ordinary sale.
 * The new bill re-books a sale that already happened, so it takes three facts from the original.
 */
data class RebookBasis(
    /**
     * The original's close. The re-applied promotions are checked against this time, not now,
     * and regardless of their current `isActive` flag — they were valid when the guest was served.
     */
    val promotionsAsOf: LocalDateTime,
    /**
     * The original's training flag, replacing the seller's current training mode. Set before the
     * voucher legs are redeemed, because a training bill must not touch real voucher balances.
     */
    val isTraining: Boolean,
    /**
     * The original's tip recipient, replacing the one a sale derives from the seller's CURRENT role —
     * a role change since the sale must not turn an employee tip into taxed turnover (or back). Set
     * before the VAT rows and the process data are built.
     */
    val tipRecipient: TipRecipient,
)
