package org.example.project.features.voucher.domain.models

import org.example.project.money.Decimal

/** The outcome of [org.example.project.features.voucher.domain.service.VoucherLedger.debit]. */
sealed interface VoucherDebit {
    /** The amount was taken off; [voucher] is the row as stored after the debit. */
    data class Debited(
        val voucher: VoucherRecord,
    ) : VoucherDebit

    /** The balance does not cover the amount; nothing was written. [remaining] is the balance that was read. */
    data class Insufficient(
        val remaining: Decimal,
    ) : VoucherDebit
}
