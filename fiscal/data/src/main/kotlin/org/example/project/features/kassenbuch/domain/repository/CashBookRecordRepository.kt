package org.example.project.features.kassenbuch.domain.repository

import org.example.project.features.kassenbuch.domain.models.CashBookChange
import org.example.project.features.kassenbuch.domain.models.CashBookRecord
import org.example.project.features.kassenbuch.domain.models.NewCashBook

/**
 * Cash books (`cash_book`) as records, and their configuration writes. Every member is non-suspend and runs on the
 * caller's transaction; none opens one, and none takes a lock.
 */
interface CashBookRecordRepository {
    /** Book [id], or null when there is none. */
    fun findById(id: Long): CashBookRecord?

    /** The books among [ids] that exist, keyed by id. Id lists of any length are read in bounded chunks. */
    fun findByIds(ids: Collection<Long>): Map<Long, CashBookRecord>

    /** The ids of every fiscal book (`is_fiscal`), any shop, ascending: the books a Z-Bon closing owns. */
    fun fiscalIds(): List<Long>

    /** The books of shop [shopId] by `sort_order`, then id; the inactive ones only when [includeInactive]. */
    fun findByShop(
        shopId: Long,
        includeInactive: Boolean,
    ): List<CashBookRecord>

    /**
     * The fiscal book of shop [shopId] (the lowest id when there is more than one), or null when the shop has none yet.
     * Read-only: the one spelling [fiscalBookFor] and the Z-Bon closing's forecast of its Eigenbelege share.
     */
    fun fiscalOf(shopId: Long): CashBookRecord?

    /**
     * The fiscal book of shop [shopId] ([fiscalOf]), **created on first use** as the active "Ladenkasse" on DATEV account `1000`,
     * close interval MANUAL, stamped with the repository's clock. Creation on first use rather than a shop-creation
     * hook: V84 backfilled the shops of its day, and this covers every shop since. It **writes** when the shop has no
     * fiscal book yet, so a caller runs it in a write transaction (`tx.run(write = true)`), even to read.
     */
    fun fiscalBookFor(shopId: Long): CashBookRecord

    /**
     * Inserts [book] and returns it as stored.
     *
     * @throws IllegalStateException when [NewCashBook.isFiscal] is true and the shop already has a fiscal book,
     *   checked in the caller's transaction before the insert. Behind the check, PostgreSQL's partial unique index
     *   `idx_cash_book_one_fiscal_per_shop` refuses a second fiscal row a concurrent transaction wrote.
     */
    fun create(book: NewCashBook): CashBookRecord

    /** Writes every column of [change] to book [id] and returns it as stored, or null when there is no such book. */
    fun update(
        id: Long,
        change: CashBookChange,
    ): CashBookRecord?

    /** Sets (or, with null, clears) the signing terminal of book [id]; false when there is no such book. */
    fun setSigningTerminal(
        id: Long,
        terminalId: Long?,
    ): Boolean
}
