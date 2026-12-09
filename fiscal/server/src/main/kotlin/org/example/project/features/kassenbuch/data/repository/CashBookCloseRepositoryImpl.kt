package org.example.project.features.kassenbuch.data.repository

import kotlinx.datetime.LocalDate
import kotlinx.datetime.LocalDateTime
import org.example.project.db.DatabaseEngine
import org.example.project.features.kassenbuch.domain.models.CashBookCloseRecord
import org.example.project.features.kassenbuch.domain.models.NewCashBookClose
import org.example.project.features.kassenbuch.domain.repository.CashBookCloseRepository
import org.example.project.fiscal.db.FiscalDatabases
import org.example.project.money.Decimal
import org.example.project.utils.toBigDecimal
import org.example.project.utils.toDecimal
import java.util.UUID

/**
 * [CashBookCloseRepository] on any [DatabaseEngine] (SQLite or PostgreSQL). Never opens a
 * transaction: every call runs in the caller's. Amounts are written and come back at the column scale (4); a created
 * close's id is read back with `EngineSql.lastInsertId()` right after its insert.
 */
class CashBookCloseRepositoryImpl(
    private val engine: DatabaseEngine,
) : CashBookCloseRepository {
    private val queries = FiscalDatabases.create(engine.driver).cashBookCloseQueries

    override fun latestFor(cashBookId: Long): CashBookCloseRecord? = queries.selectLatestOfBook(cashBookId, ::record).executeAsOneOrNull()

    override fun historyOf(cashBookId: Long): List<CashBookCloseRecord> = queries.selectHistoryOfBook(cashBookId, ::record).executeAsList()

    override fun create(close: NewCashBookClose): CashBookCloseRecord {
        queries.insert(
            cashBookId = close.cashBookId,
            periodStart = close.periodStart,
            periodEnd = close.periodEnd,
            bookBalance = close.bookBalance.toDecimal(),
            countedBalance = close.countedBalance.toDecimal(),
            difference = close.difference.toDecimal(),
            differenceHeaderId = close.differenceHeaderId,
            closedBy = close.closedBy.toString(),
            closedAt = close.closedAt,
            notes = close.notes,
        )
        val id = engine.sql.lastInsertId()
        return checkNotNull(queries.selectById(id, ::record).executeAsOneOrNull()) { "Cash book close $id not readable right after its insert" }
    }

    /** One row of the explicit column list every select in `CashBookClose.sq` shares, in the record's order. */
    @Suppress("LongParameterList")
    private fun record(
        id: Long,
        cashBookId: Long,
        periodStart: LocalDate,
        periodEnd: LocalDate,
        bookBalance: Decimal,
        countedBalance: Decimal,
        difference: Decimal,
        differenceHeaderId: Long?,
        closedBy: String,
        closedAt: LocalDateTime,
        notes: String?,
    ) = CashBookCloseRecord(
        id = id,
        cashBookId = cashBookId,
        periodStart = periodStart,
        periodEnd = periodEnd,
        bookBalance = bookBalance.toBigDecimal(),
        countedBalance = countedBalance.toBigDecimal(),
        difference = difference.toBigDecimal(),
        differenceHeaderId = differenceHeaderId,
        closedBy = UUID.fromString(closedBy),
        closedAt = closedAt,
        notes = notes,
    )
}
