package org.example.project.features.cardTerminal.domain.models

import kotlinx.datetime.LocalDateTime

/** A settlement to store: a [CardSettlementRecord] before it has an id, a `created_at` (the repository stamps that) or details. */
data class NewCardSettlement(
    val cardTerminalId: Long,
    val zbonId: Long?,
    val settlementTime: LocalDateTime,
    val success: Boolean,
    val resultCode: Int,
    val receiptText: String?,
    val totalAmountCents: Long,
    val totalTransactionCount: Int,
)
