package org.example.project.features.cardTerminal.domain.models

import kotlinx.datetime.LocalDateTime

/**
 * An approved authorization to record: a [CardTransactionRecord] before it has an id, a payment or a `created_at`
 * (the repository stamps that). The amount stays in cents (parity).
 */
data class NewCardTransaction(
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
)
