package org.example.project.features.kassenbuch

import kotlinx.coroutines.runBlocking
import kotlinx.datetime.LocalDate
import kotlinx.datetime.LocalDateTime
import org.example.project.db.DatabaseEngine
import org.example.project.db.adapters.LocalDateTimeTextAdapter
import org.example.project.features.kassenbuch.data.repository.CashBookCloseRepositoryImpl
import org.example.project.features.kassenbuch.domain.models.CashBookCloseRecord
import org.example.project.features.kassenbuch.domain.models.NewCashBookClose
import org.example.project.features.kassenbuch.domain.repository.CashBookCloseRepository
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import java.math.BigDecimal
import java.util.UUID
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Behaviour [CashBookCloseRepositoryImpl] must show on every engine. Subclasses supply a fresh, empty database with the
 * fiscal schema per test through [newEngine]. Fixture rows are inserted with raw SQL, out of id order: book 2 (Tresor)
 * has closes 5, 3, 4 and 1, where 3 and 4 share a `period_end`; book 3 has close 2, the latest `period_end` of all;
 * book 1 was never closed.
 */
abstract class CashBookCloseRepositoryContract {
    abstract fun newEngine(): DatabaseEngine

    /** Cleanup that must run once the engine is closed (deleting a database file). */
    protected open fun afterEngineClosed() = Unit

    protected open fun newRepository(engine: DatabaseEngine): CashBookCloseRepository = CashBookCloseRepositoryImpl(engine)

    private lateinit var engine: DatabaseEngine
    private lateinit var repository: CashBookCloseRepository

    @BeforeEach
    fun setUpContract() {
        engine = newEngine()
        repository = newRepository(engine)
        execute("INSERT INTO shop_info (shop_id) VALUES (1)")
        execute("INSERT INTO employees (employee_id) VALUES ('$EMPLOYEE')")
        execute("INSERT INTO employees (employee_id) VALUES ('$OTHER_EMPLOYEE')")
        book(1, "Ladenkasse", fiscal = true)
        book(2, "Tresor", fiscal = false)
        book(3, "Nebenkasse", fiscal = false)
        execute(
            "INSERT INTO kassenbuch_header (id, shop_id, cash_book_id, employee_id, entry_type, beleg_nr, beleg_datum, " +
                "belegtext, waehrung, total_amount, current_balance, tse_signing_status, is_locked, is_zbon_aggregate, " +
                "created_at) VALUES (9, 1, 2, '$EMPLOYEE', 'CASH_SHORTAGE', '2026-04-0009', '30.04.2026', 'Kassendifferenz', " +
                "'EUR', '-0.9500', '384.1000', 'NOT_APPLICABLE', TRUE, FALSE, ${at(2026, 4, 30, 18, 0).literal()})",
        )
        close(5, bookId = 2, start = "2026-03-01", end = "2026-03-31")
        close(3, bookId = 2, start = "2026-04-01", end = "2026-04-30")
        close(
            4,
            bookId = 2,
            start = "2026-03-15",
            end = "2026-04-30",
            book = "385.05",
            counted = "384.1",
            difference = "-0.95",
            differenceHeaderId = 9,
            closedBy = OTHER_EMPLOYEE,
            closedAt = at(2026, 4, 30, 18, 0, 1, 250_001),
            notes = "Nachzählung",
        )
        close(1, bookId = 2, start = "2026-01-01", end = "2026-02-28")
        close(2, bookId = 3, start = "2026-12-01", end = "2026-12-31")
    }

    @AfterEach
    fun closeEngine() {
        engine.close()
        afterEngineClosed()
    }

    private fun <T> inTransaction(block: () -> T): T = runBlocking { engine.transactor.run(write = true, block = block) }

    private fun execute(sql: String) = inTransaction { engine.driver.execute(null, sql, 0) }

    private fun String?.literal(): String = if (this == null) "NULL" else "'$this'"

    private fun Long?.literal(): String = this?.toString() ?: "NULL"

    private fun LocalDateTime.literal(): String = "'${LocalDateTimeTextAdapter.encode(this)}'"

    private fun book(
        id: Long,
        name: String,
        fiscal: Boolean,
    ) = execute(
        "INSERT INTO cash_book (id, shop_id, \"name\", is_fiscal, datev_account, created_at) " +
            "VALUES ($id, 1, '$name', ${if (fiscal) "TRUE" else "FALSE"}, '1000', ${at(2026, 1, 1, 0, 0).literal()})",
    )

    /** A `cash_book_close` row; the amounts are written as given, so a value below the column scale is possible. */
    @Suppress("LongParameterList")
    private fun close(
        id: Long,
        bookId: Long,
        start: String,
        end: String,
        book: String = "100.0000",
        counted: String = "100.0000",
        difference: String = "0.0000",
        differenceHeaderId: Long? = null,
        closedBy: String = EMPLOYEE,
        closedAt: LocalDateTime = at(2026, 5, 1, 9, 0),
        notes: String? = null,
    ) = execute(
        "INSERT INTO cash_book_close (id, cash_book_id, period_start, period_end, book_balance, counted_balance, difference, " +
            "difference_header_id, closed_by, closed_at, notes) VALUES ($id, $bookId, '$start', '$end', '$book', '$counted', " +
            "'$difference', ${differenceHeaderId.literal()}, '$closedBy', ${closedAt.literal()}, ${notes.literal()})",
    )

    @Test
    fun `latestFor and historyOf order by period_end DESC then id DESC`() {
        assertEquals(listOf(4L, 3L, 5L, 1L), inTransaction { repository.historyOf(2) }.map { it.id })
        assertEquals(4L, inTransaction { repository.latestFor(2) }?.id)
        assertEquals(listOf(2L), inTransaction { repository.historyOf(3) }.map { it.id })
        assertEquals(2L, inTransaction { repository.latestFor(3) }?.id)
    }

    @Test
    fun `a book never closed has no latest close and an empty history`() {
        assertNull(inTransaction { repository.latestFor(1) })
        assertEquals(emptyList(), inTransaction { repository.historyOf(1) })
        assertNull(inTransaction { repository.latestFor(99) })
    }

    @Test
    fun `every column reads back as stored, decimals at scale 4`() {
        val expected =
            CashBookCloseRecord(
                id = 4,
                cashBookId = 2,
                periodStart = LocalDate(2026, 3, 15),
                periodEnd = LocalDate(2026, 4, 30),
                bookBalance = BigDecimal("385.0500"),
                countedBalance = BigDecimal("384.1000"),
                difference = BigDecimal("-0.9500"),
                differenceHeaderId = 9,
                closedBy = UUID.fromString(OTHER_EMPLOYEE),
                closedAt = at(2026, 4, 30, 18, 0, 1, 250_001),
                notes = "Nachzählung",
            )
        val latest = checkNotNull(inTransaction { repository.latestFor(2) })
        assertEquals(expected, latest)
        // BigDecimal equality ignores nothing here, but the wire prints toPlainString: pin the scale explicitly.
        assertEquals(listOf("385.0500", "384.1000", "-0.9500"), listOf(latest.bookBalance, latest.countedBalance, latest.difference).map { it.toPlainString() })
        val plain = inTransaction { repository.historyOf(2) }.single { it.id == 5L }
        assertEquals(listOf("100.0000", "100.0000", "0.0000"), listOf(plain.bookBalance, plain.countedBalance, plain.difference).map { it.toPlainString() })
        assertNull(plain.differenceHeaderId)
        assertNull(plain.notes)
    }

    @Test
    fun `create round-trips at scale 4`() {
        // The fixture's closes carry explicit ids, which a PostgreSQL sequence does not skip: start empty.
        execute("DELETE FROM cash_book_close")
        val close =
            NewCashBookClose(
                cashBookId = 1,
                periodStart = LocalDate(2026, 5, 1),
                periodEnd = LocalDate(2026, 5, 31),
                bookBalance = BigDecimal("385.05"),
                countedBalance = BigDecimal("384.1"),
                difference = BigDecimal("-0.95"),
                differenceHeaderId = 9,
                closedBy = UUID.fromString(OTHER_EMPLOYEE),
                closedAt = at(2026, 5, 31, 18, 0, 1, 250_001),
                notes = "Nachzählung",
            )

        val stored = inTransaction { repository.create(close) }

        val expected =
            CashBookCloseRecord(
                id = stored.id,
                cashBookId = 1,
                periodStart = LocalDate(2026, 5, 1),
                periodEnd = LocalDate(2026, 5, 31),
                bookBalance = BigDecimal("385.0500"),
                countedBalance = BigDecimal("384.1000"),
                difference = BigDecimal("-0.9500"),
                differenceHeaderId = 9,
                closedBy = UUID.fromString(OTHER_EMPLOYEE),
                closedAt = at(2026, 5, 31, 18, 0, 1, 250_001),
                notes = "Nachzählung",
            )
        assertEquals(expected, stored)
        assertEquals(listOf("385.0500", "384.1000", "-0.9500"), listOf(stored.bookBalance, stored.countedBalance, stored.difference).map { it.toPlainString() })
        assertEquals(expected, inTransaction { repository.latestFor(1) })

        val plain = inTransaction { repository.create(close.copy(cashBookId = 3, differenceHeaderId = null, notes = null, difference = BigDecimal.ZERO)) }
        assertNull(plain.differenceHeaderId)
        assertNull(plain.notes)
        assertEquals("0.0000", plain.difference.toPlainString())
        assertEquals(listOf(plain.id), inTransaction { repository.historyOf(3) }.map { it.id })
        assertTrue(plain.id != stored.id)
    }

    private companion object {
        const val EMPLOYEE = "6f1c2b9e-3a4d-4e5f-8a7b-9c0d1e2f3a4b"
        const val OTHER_EMPLOYEE = "0a9b8c7d-6e5f-4a3b-2c1d-0e9f8a7b6c5d"

        fun at(
            year: Int,
            month: Int,
            day: Int,
            hour: Int,
            minute: Int,
            second: Int = 0,
            micros: Int = 0,
        ) = LocalDateTime(year, month, day, hour, minute, second, micros * 1_000)
    }
}
