package org.example.project.features.cardTerminal.data.repository

import kotlinx.datetime.LocalDateTime
import org.example.project.db.DatabaseEngine
import org.example.project.ecr.db.EcrDatabases
import org.example.project.features.cardTerminal.domain.models.CardSettlementDetailRecord
import org.example.project.features.cardTerminal.domain.models.CardSettlementRecord
import org.example.project.features.cardTerminal.domain.models.NewCardSettlement
import org.example.project.features.cardTerminal.domain.models.NewCardSettlementDetail
import org.example.project.features.cardTerminal.domain.repository.CardSettlementRepository
import org.example.project.utils.formatter.currentTimeStamp

/**
 * [CardSettlementRepository] on any [DatabaseEngine] (SQLite or PostgreSQL): one set
 * of queries (`CardSettlement.sq`). Never opens a transaction; the calling service owns it.
 *
 * [now] supplies `created_at`; `settlement_time` is the caller's.
 */
class CardSettlementRepositoryImpl(
    private val engine: DatabaseEngine,
    private val now: () -> LocalDateTime = ::currentTimeStamp,
) : CardSettlementRepository {
    private val queries = EcrDatabases.create(engine.driver).cardSettlementQueries

    override fun listByZbon(zbonId: Long): List<CardSettlementRecord> = withDetails(queries.selectByZbon(zbonId, ::toHeader).executeAsList())

    override fun lastSuccessfulSettlementTime(terminalId: Long): LocalDateTime? = queries.lastSuccessfulSettlementTime(terminalId).executeAsOne().MAX

    override fun create(
        new: NewCardSettlement,
        details: List<NewCardSettlementDetail>,
    ): CardSettlementRecord {
        queries.insert(
            card_terminal_id = new.cardTerminalId,
            zbon_id = new.zbonId,
            settlement_time = new.settlementTime,
            success = new.success,
            result_code = new.resultCode.toLong(),
            receipt_text = new.receiptText,
            total_amount_cents = new.totalAmountCents,
            total_transaction_count = new.totalTransactionCount.toLong(),
            created_at = now(),
        )
        val id = engine.sql.lastInsertId()
        details.forEach { detail ->
            queries.insertDetail(
                card_settlement_id = id,
                card_type = detail.cardType.toLong(),
                card_type_name = detail.cardTypeName,
                transaction_count = detail.transactionCount.toLong(),
                total_amount_cents = detail.totalAmountCents,
            )
        }
        val header = checkNotNull(queries.selectById(id, ::toHeader).executeAsOneOrNull()) { "Card settlement $id vanished after its insert" }
        return withDetails(listOf(header)).single()
    }

    /** Attaches the details of all [headers] with one query, each settlement's in id order. */
    private fun withDetails(headers: List<CardSettlementRecord>): List<CardSettlementRecord> {
        if (headers.isEmpty()) return headers
        val bySettlement =
            queries
                .selectDetailsBySettlements(headers.map { it.id }, ::toDetail)
                .executeAsList()
                .groupBy { it.cardSettlementId }
        return headers.map { it.copy(details = bySettlement[it.id].orEmpty()) }
    }

    @Suppress("LongParameterList") // the column list of a card_settlement row
    private fun toHeader(
        id: Long,
        cardTerminalId: Long,
        zbonId: Long?,
        settlementTime: LocalDateTime,
        success: Boolean,
        resultCode: Long,
        receiptText: String?,
        totalAmountCents: Long,
        totalTransactionCount: Long,
        createdAt: LocalDateTime,
    ) = CardSettlementRecord(
        id = id,
        cardTerminalId = cardTerminalId,
        zbonId = zbonId,
        settlementTime = settlementTime,
        success = success,
        resultCode = resultCode.toInt(),
        receiptText = receiptText,
        totalAmountCents = totalAmountCents,
        totalTransactionCount = totalTransactionCount.toInt(),
        createdAt = createdAt,
        details = emptyList(),
    )

    private fun toDetail(
        id: Long,
        cardSettlementId: Long,
        cardType: Long,
        cardTypeName: String,
        transactionCount: Long,
        totalAmountCents: Long,
    ) = CardSettlementDetailRecord(
        id = id,
        cardSettlementId = cardSettlementId,
        cardType = cardType.toInt(),
        cardTypeName = cardTypeName,
        transactionCount = transactionCount.toInt(),
        totalAmountCents = totalAmountCents,
    )
}
