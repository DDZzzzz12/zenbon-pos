package org.example.project.features.kassenbuch.data.repository

import kotlinx.datetime.LocalDateTime
import org.example.project.core.domain.enums.kassenbuch.CashBookCloseInterval
import org.example.project.db.DatabaseEngine
import org.example.project.features.kassenbuch.domain.models.CashBookChange
import org.example.project.features.kassenbuch.domain.models.CashBookRecord
import org.example.project.features.kassenbuch.domain.models.NewCashBook
import org.example.project.features.kassenbuch.domain.repository.CashBookRecordRepository
import org.example.project.fiscal.db.FiscalDatabases

/**
 * [CashBookRecordRepository] on any [DatabaseEngine] (SQLite or PostgreSQL). Never opens a
 * transaction and never takes a lock: every call runs in the caller's transaction, as the entity repository did. [now]
 * is the shop clock that stamps `created_at`; the column adapter keeps it to the microsecond.
 *
 * Id lists are read in chunks of [IN_LIST_CHUNK]. A created book's generated id is read back with
 * `EngineSql.lastInsertId()` in the same transaction, right after the insert.
 */
class CashBookRecordRepositoryImpl(
    private val engine: DatabaseEngine,
    private val now: () -> LocalDateTime,
) : CashBookRecordRepository {
    private val queries = FiscalDatabases.create(engine.driver).cashBookQueries

    override fun findById(id: Long): CashBookRecord? = queries.selectById(id, ::record).executeAsOneOrNull()

    override fun findByIds(ids: Collection<Long>): Map<Long, CashBookRecord> =
        ids
            .distinct()
            .chunked(IN_LIST_CHUNK)
            .flatMap { chunk -> queries.selectByIds(chunk, ::record).executeAsList() }
            .associateBy { it.id }

    override fun fiscalIds(): List<Long> = queries.selectFiscalIds().executeAsList()

    override fun findByShop(
        shopId: Long,
        includeInactive: Boolean,
    ): List<CashBookRecord> = queries.selectByShop(shopId, includeInactive, ::record).executeAsList()

    override fun fiscalBookFor(shopId: Long): CashBookRecord =
        fiscalOf(shopId)
            ?: create(
                NewCashBook(
                    shopId = shopId,
                    name = FISCAL_BOOK_NAME,
                    isFiscal = true,
                    datevAccount = FISCAL_BOOK_ACCOUNT,
                    kost1 = null,
                    kost2 = null,
                    closeInterval = CashBookCloseInterval.MANUAL,
                ),
            )

    override fun create(book: NewCashBook): CashBookRecord {
        if (book.isFiscal) {
            val existing = fiscalOf(book.shopId)
            check(existing == null) { "Shop ${book.shopId} already has a fiscal cash book (id=${existing?.id})" }
        }
        queries.insert(
            shopId = book.shopId,
            name = book.name,
            isFiscal = book.isFiscal,
            datevAccount = book.datevAccount,
            kost1 = book.kost1,
            kost2 = book.kost2,
            closeInterval = book.closeInterval.name,
            createdAt = now(),
        )
        val id = engine.sql.lastInsertId()
        return checkNotNull(findById(id)) { "Cash book $id not readable right after its insert" }
    }

    override fun update(
        id: Long,
        change: CashBookChange,
    ): CashBookRecord? {
        val rows =
            queries.update(
                name = change.name,
                datevAccount = change.datevAccount,
                closeInterval = change.closeInterval.name,
                kost1 = change.kost1,
                kost2 = change.kost2,
                isActive = change.isActive,
                sortOrder = change.sortOrder.toLong(),
                id = id,
            )
        if (rows.value == 0L) return null
        return findById(id)
    }

    override fun setSigningTerminal(
        id: Long,
        terminalId: Long?,
    ): Boolean = queries.setSigningTerminal(terminalId = terminalId, id = id).value == 1L

    override fun fiscalOf(shopId: Long): CashBookRecord? = queries.selectFiscalOfShop(shopId, ::record).executeAsOneOrNull()

    /** One row of the explicit column list every select in `CashBook.sq` shares, in the record's order. */
    @Suppress("LongParameterList")
    private fun record(
        id: Long,
        shopId: Long,
        name: String,
        isFiscal: Boolean,
        datevAccount: String,
        kost1: String?,
        kost2: String?,
        closeInterval: String,
        isActive: Boolean,
        sortOrder: Long,
        signingTerminalId: Long?,
        createdAt: LocalDateTime,
    ) = CashBookRecord(
        id = id,
        shopId = shopId,
        name = name,
        isFiscal = isFiscal,
        datevAccount = datevAccount,
        kost1 = kost1,
        kost2 = kost2,
        closeInterval = CashBookCloseInterval.valueOf(closeInterval),
        isActive = isActive,
        sortOrder = sortOrder.toInt(),
        signingTerminalId = signingTerminalId,
        createdAt = createdAt,
    )

    private companion object {
        /** Ids per `IN` list, below every engine's bind-parameter limit. */
        const val IN_LIST_CHUNK = 500

        /** The fiscal book [fiscalBookFor] creates: the register drawer, on DATEV Sachkonto 1000 Kasse. */
        const val FISCAL_BOOK_NAME = "Ladenkasse"
        const val FISCAL_BOOK_ACCOUNT = "1000"
    }
}
