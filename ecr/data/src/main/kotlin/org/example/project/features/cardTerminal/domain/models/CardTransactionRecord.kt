package org.example.project.features.cardTerminal.domain.models

import kotlinx.datetime.LocalDateTime

/** One `card_transaction` row. The amount stays in cents ([amountCents]; kept for parity, slice-2 follow-up 6). */
data class CardTransactionRecord(
    val id: Long,
    val paymentId: Long?,
    val cardTerminalId: Long,
    val traceNumber: String,
    val receiptNumber: String?,
    val amountCents: Long,
    val currency: String,
    val cardType: Int?,
    val cardTypeName: String?,
    val panLast4: String?,
    val expiryDate: String?,
    val aid: String?,
    val paymentType: String,
    val resultCode: Int,
    val receiptTextMerchant: String?,
    val receiptTextCustomer: String?,
    val transactionTime: LocalDateTime,
    val createdAt: LocalDateTime,
)
