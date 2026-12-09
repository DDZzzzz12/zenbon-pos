package org.example.project.features.zBon.domain

import kotlinx.datetime.LocalDateTime
import kotlinx.datetime.number
import org.example.project.core.domain.enums.kassenbuch.KassenbuchEntryType
import org.example.project.features.kassenbuch.domain.KassenbuchBelegNumbers
import org.example.project.utils.toBigDecimal
import org.example.project.utils.toDecimal
import java.math.BigDecimal

/**
 * The closing's own Kassenbuch writes, simulated in memory so that its Eigenbelege can be forecast before anything is
 * written (lead ruling 6, (A″)). Pure: the caller reads each touched book's state once and hands it over in [books].
 *
 * Per book it holds the month's Beleg-Nr series ([Book.series], every `beleg_nr` of the book in [at]'s month) and the
 * running balance ([Book.balance], the book's newest `current_balance`, whatever shop booked it). [next] issues the
 * number the row writer would issue next (`KassenbuchBelegNumbers.next` over the series, which it then extends), and
 * [book] advances the balance by an entry's total as `insertEntry` stores it, and keeps the entry for [entriesOf].
 *
 * Every total and balance passes through the column's representation (`toDecimal().toBigDecimal()`, the round trip
 * the repository applies), so a figure a writer reads back equals the simulated one.
 */
class ClosingLedgerSimulation(
    private val at: LocalDateTime,
    books: Map<Long, Book>,
) {
    /** What one touched book holds before the closing: its month's series and its balance. */
    data class Book(
        val series: List<String>,
        val balance: BigDecimal,
    )

    private val series: MutableMap<Long, MutableList<String>> = books.mapValuesTo(mutableMapOf()) { it.value.series.toMutableList() }
    private val balances: MutableMap<Long, BigDecimal> = books.mapValuesTo(mutableMapOf()) { it.value.balance.atColumnScale() }
    private val entries: MutableMap<Long, MutableList<Pair<KassenbuchEntryType, BigDecimal>>> = mutableMapOf()

    /** The next Beleg-Nr of book [bookId] at [at], which this simulation then counts as issued. */
    fun next(bookId: Long): String {
        val numbers = series.getValue(bookId)
        return KassenbuchBelegNumbers.next(numbers, at).also { numbers += it }
    }

    /** Books an entry of [entryType] with [total] into book [bookId]. */
    fun book(
        bookId: Long,
        entryType: KassenbuchEntryType,
        total: BigDecimal,
    ) {
        val stored = total.atColumnScale()
        balances[bookId] = (balances.getValue(bookId) + stored).atColumnScale()
        entries.getOrPut(bookId) { mutableListOf() } += entryType to stored
    }

    /** Book [bookId]'s balance after the entries simulated so far. */
    fun balance(bookId: Long): BigDecimal = balances.getValue(bookId)

    /** The entries simulated into book [bookId], in booking order, as type and stored total. */
    fun entriesOf(bookId: Long): List<Pair<KassenbuchEntryType, BigDecimal>> = entries[bookId].orEmpty().toList()

    private fun BigDecimal.atColumnScale(): BigDecimal = toDecimal().toBigDecimal()

    companion object {
        /** The closing's `belegDatum` at [at]: `DD.MM.YYYY`. */
        @Suppress("DefaultLocale")
        fun belegDatumOf(at: LocalDateTime): String = String.format("%02d.%02d.%04d", at.day, at.month.number, at.year)

        /** The month prefix [at]'s numbers carry; what a touched book's [Book.series] is read for. */
        fun prefixOf(at: LocalDateTime): String = KassenbuchBelegNumbers.prefix(at)
    }
}
