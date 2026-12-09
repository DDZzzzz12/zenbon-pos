package org.example.project.features.cardTerminal.domain.models

/** A card type's line to store with a [NewCardSettlement]. */
data class NewCardSettlementDetail(
    val cardType: Int,
    val cardTypeName: String,
    val transactionCount: Int,
    val totalAmountCents: Long,
)
