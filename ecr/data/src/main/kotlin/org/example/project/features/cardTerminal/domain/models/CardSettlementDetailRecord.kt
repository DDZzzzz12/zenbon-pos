package org.example.project.features.cardTerminal.domain.models

/** One card type's line of a [CardSettlementRecord]; the amount stays in cents (parity). */
data class CardSettlementDetailRecord(
    val id: Long,
    val cardSettlementId: Long,
    val cardType: Int,
    val cardTypeName: String,
    val transactionCount: Int,
    val totalAmountCents: Long,
)
