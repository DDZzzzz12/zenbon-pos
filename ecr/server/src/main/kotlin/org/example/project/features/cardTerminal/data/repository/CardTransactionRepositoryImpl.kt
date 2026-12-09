package org.example.project.features.cardTerminal.data.repository

import kotlinx.datetime.LocalDateTime
import org.example.project.db.DatabaseEngine
import org.example.project.ecr.db.EcrDatabases
import org.example.project.features.cardTerminal.domain.models.CardTransactionRecord
import org.example.project.features.cardTerminal.domain.models.NewCardTransaction
import org.example.project.features.cardTerminal.domain.repository.CardTransactionRepository
import org.example.project.utils.formatter.currentTimeStamp

/**
 * [CardTransactionRepository] on any [DatabaseEngine] (SQLite or PostgreSQL): one set
 * of queries (`CardTransaction.sq`). Never opens a transaction; the calling service owns it.
 *
 * [now] supplies `created_at`; `transaction_time` is the caller's.
 */
class CardTransactionRepositoryImpl(
    private val engine: DatabaseEngine,
    private val now: () -> LocalDateTime = ::currentTimeStamp,
) : CardTransactionRepository {
    private val queries = EcrDatabases.create(engine.driver).cardTransactionQueries

    override fun create(new: NewCardTransaction): CardTransactionRecord {
        queries.insert(
            card_terminal_id = new.cardTerminalId,
            trace_number = new.traceNumber,
            receipt_number = new.receiptNumber,
            amount_cents = new.amountCents,
            currency = new.currency,
            card_type = new.cardType?.toLong(),
            card_type_name = new.cardTypeName,
            pan_last4 = new.panLast4,
            expiry_date = new.expiryDate,
            aid = new.aid,
            payment_type = new.paymentType,
            result_code = new.resultCode.toLong(),
            receipt_text_merchant = new.receiptTextMerchant,
            receipt_text_customer = new.receiptTextCustomer,
            transaction_time = new.transactionTime,
            created_at = now(),
        )
        val id = engine.sql.lastInsertId()
        return checkNotNull(queries.selectById(id, ::toRecord).executeAsOneOrNull()) { "Card transaction $id vanished after its insert" }
    }

    override fun listByTerminalSince(
        terminalId: Long,
        since: LocalDateTime?,
    ): List<CardTransactionRecord> =
        if (since == null) {
            queries.selectByTerminal(terminalId, ::toRecord).executeAsList()
        } else {
            queries.selectByTerminalSince(terminalId, since, ::toRecord).executeAsList()
        }

    override fun exists(id: Long): Boolean = queries.countById(id).executeAsOne() > 0

    override fun paymentExists(paymentId: Long): Boolean = queries.paymentExists(paymentId).executeAsOne() > 0

    override fun setPayment(
        id: Long,
        paymentId: Long,
    ) {
        queries.setPayment(paymentId = paymentId, id = id)
    }

    @Suppress("LongParameterList") // the column list of a card_transaction row
    private fun toRecord(
        id: Long,
        paymentId: Long?,
        cardTerminalId: Long,
        traceNumber: String,
        receiptNumber: String?,
        amountCents: Long,
        currency: String,
        cardType: Long?,
        cardTypeName: String?,
        panLast4: String?,
        expiryDate: String?,
        aid: String?,
        paymentType: String,
        resultCode: Long,
        receiptTextMerchant: String?,
        receiptTextCustomer: String?,
        transactionTime: LocalDateTime,
        createdAt: LocalDateTime,
    ) = CardTransactionRecord(
        id = id,
        paymentId = paymentId,
        cardTerminalId = cardTerminalId,
        traceNumber = traceNumber,
        receiptNumber = receiptNumber,
        amountCents = amountCents,
        currency = currency,
        cardType = cardType?.toInt(),
        cardTypeName = cardTypeName,
        panLast4 = panLast4,
        expiryDate = expiryDate,
        aid = aid,
        paymentType = paymentType,
        resultCode = resultCode.toInt(),
        receiptTextMerchant = receiptTextMerchant,
        receiptTextCustomer = receiptTextCustomer,
        transactionTime = transactionTime,
        createdAt = createdAt,
    )
}
