package org.example.project.features.kassenbuch.domain

import kotlinx.datetime.DateTimeUnit
import kotlinx.datetime.LocalDate
import kotlinx.datetime.plus
import org.example.project.features.kassenbuch.domain.models.CashBookRecord
import org.example.project.features.kassenbuch.domain.repository.CashBookCloseRepository
import org.example.project.features.kassenbuch.domain.repository.CashBookRecordRepository
import org.example.project.features.kassenbuch.domain.repository.ZBonCloseReader
import org.example.project.utils.formatter.currentTimeStamp

/**
 * "When was this cash book last closed?" — the single place that branches on [CashBookRecord.isFiscal]
 * to answer it.
 *
 * The fiscal Ladenkasse is closed by a Z-Bon, the legally defined Kassenabschluss; every other
 * book is closed by a Kassensturz, recorded as a `cash_book_close` row. The two are deliberately
 * NOT unified into one table — a Z-Bon writing a parallel `cash_book_close` row would be a second
 * source of truth for the same event, at a different cadence, from inside the transaction this
 * whole cash-book-dimension effort avoids disturbing (`ZBonServiceImpl.createReport`). Every
 * consumer that needs "closed when" would otherwise repeat the `if (isFiscal) ... else ...`
 * branch; this resolver confines it to exactly one place.
 *
 * Read-only — writes nothing. Every member is non-suspend and runs on the caller's transaction; none opens one.
 */
class CashBookCloseStatusResolver(
    private val books: CashBookRecordRepository,
    private val closes: CashBookCloseRepository,
    private val zBons: ZBonCloseReader,
) {
    /** The book's most recent closing, or null if it has never been closed. */
    fun lastClose(cashBookId: Long): CashBookCloseStatus? {
        val book = books.findById(cashBookId) ?: return null
        return if (book.isFiscal) lastZBonClose(book) else lastKassensturzClose(cashBookId)
    }

    /** The still-open period: (day after the last close .. today), or null if never closed. */
    fun openPeriod(cashBookId: Long): ClosedRange<LocalDate>? {
        val last = lastClose(cashBookId) ?: return null
        val start = last.periodEnd.plus(1, DateTimeUnit.DAY)
        return start..currentTimeStamp().date
    }

    /**
     * The fiscal book is shop-wide, not per-book: there is exactly one fiscal book per shop, so
     * that shop's latest Z-Bon IS that book's last close. `zbon` carries no `cash_book_id` to
     * filter on — a Z-Bon is not scoped to a cash book at all — so the scoping is done by SHOP.
     *
     * The shop filter matters even though the system is single-shop today: without it, asking a
     * book about its last close would answer from *any* shop's Z-Bon, which is the same
     * cross-tenant leak already fixed once in the Kassenbuch balance read (scoped by shop and book). The
     * book knows its shop, so scoping costs nothing and the design is documented as multi-shop
     * ready.
     *
     * The highest `zbon_nummer`, the Z-Bon's own sequence, mirroring `OpenBusinessCheck.hasOpenBills`.
     */
    private fun lastZBonClose(book: CashBookRecord): CashBookCloseStatus? {
        val zBon = zBons.latestOfShop(book.shopId) ?: return null
        return CashBookCloseStatus(
            cashBookId = book.id,
            closeKind = CloseKind.Z_BON,
            closedAt = zBon.endTime,
            periodEnd = zBon.endTime.date,
            balanceAtClose = zBon.closingBalance,
            countedBalance = null,
        )
    }

    private fun lastKassensturzClose(cashBookId: Long): CashBookCloseStatus? {
        val close = closes.latestFor(cashBookId) ?: return null
        return CashBookCloseStatus(
            cashBookId = cashBookId,
            closeKind = CloseKind.KASSENSTURZ,
            closedAt = close.closedAt,
            periodEnd = close.periodEnd,
            balanceAtClose = close.bookBalance,
            countedBalance = close.countedBalance,
        )
    }
}
