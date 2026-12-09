package org.example.project.features.cardTerminal.domain.repository

import kotlinx.datetime.LocalDateTime
import org.example.project.features.cardTerminal.domain.models.CardTransactionRecord
import org.example.project.features.cardTerminal.domain.models.NewCardTransaction

/**
 * Data access for `card_transaction`. Returns records; never opens a transaction, the calling service owns it.
 * Amounts stay in cents (parity).
 */
interface CardTransactionRepository {
    /** Records an authorization with no payment yet. An unknown terminal is a foreign-key violation. */
    fun create(new: NewCardTransaction): CardTransactionRecord

    /** The terminal's transactions strictly after [since] (all of them for `null`), ordered by id. */
    fun listByTerminalSince(
        terminalId: Long,
        since: LocalDateTime?,
    ): List<CardTransactionRecord>

    fun exists(id: Long): Boolean

    fun paymentExists(paymentId: Long): Boolean

    /** Links the transaction to its bill payment; the caller checks both ids exist first. */
    fun setPayment(
        id: Long,
        paymentId: Long,
    )
}
