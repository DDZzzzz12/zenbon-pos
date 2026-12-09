package org.example.project.features.cardTerminal.domain.models

import kotlinx.datetime.LocalDateTime

/** A stored end-of-day settlement with its [details] in id order; the amount stays in cents (parity). */
data class CardSettlementRecord(
    val id: Long,
    val cardTerminalId: Long,
    val zbonId: Long?,
    val settlementTime: LocalDateTime,
    val success: Boolean,
    val resultCode: Int,
    val receiptText: String?,
    val totalAmountCents: Long,
    val totalTransactionCount: Int,
    val createdAt: LocalDateTime,
    val details: List<CardSettlementDetailRecord>,
)
