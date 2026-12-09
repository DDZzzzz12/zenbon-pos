package org.example.project.features.kassenbuch

import kotlinx.coroutines.runBlocking
import kotlinx.datetime.LocalDateTime
import org.example.project.core.domain.enums.kassenbuch.CorrectionRole
import org.example.project.core.domain.enums.kassenbuch.KassenbuchEntryType
import org.example.project.core.domain.enums.kassenbuch.KassenbuchLineKind
import org.example.project.core.domain.enums.tse.TseSigningStatus
import org.example.project.db.DatabaseEngine
import org.example.project.db.adapters.LocalDateTimeTextAdapter
import org.example.project.features.kassenbuch.data.repository.CashBookRecordRepositoryImpl
import org.example.project.features.kassenbuch.data.repository.KassenbuchRecordRepositoryImpl
import org.example.project.features.kassenbuch.data.service.KassenbuchEntryWriter
import org.example.project.features.kassenbuch.domain.models.KassenbuchHeaderRecord
import org.example.project.features.kassenbuch.domain.models.NewKassenbuchEntry
import org.example.project.features.kassenbuch.domain.models.NewKassenbuchLine
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import java.math.BigDecimal
import java.util.UUID
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull

/**
 * Behaviour [KassenbuchEntryWriter] must show on every engine, on the caller's transaction. Subclasses supply a fresh,
 * empty database with the fiscal schema per test through [newEngine]. Fixture rows are inserted with raw SQL: shops 1
 * and 2; books 1 (the fiscal Ladenkasse of shop 1), 2 (a Tresor of shop 1) and 3 (the fiscal book of shop 2); payment
 * type 4; entry 50 in book 1 with balance 100.0000. The writer's clock is [NOW] (March 2026).
 */
abstract class KassenbuchEntryWriterContract {
    abstract fun newEngine(): DatabaseEngine

    /** Cleanup that must run once the engine is closed (deleting a database file). */
    protected open fun afterEngineClosed() = Unit

    protected lateinit var engine: DatabaseEngine
    protected val paymentTypes = KnownPaymentTypes(setOf(4L))
    private lateinit var writer: KassenbuchEntryWriter
    private lateinit var records: KassenbuchRecordRepositoryImpl

    /** The writer under test; a characterisation leg replaces it with today's entity code. */
    protected open fun create(entry: NewKassenbuchEntry): KassenbuchHeaderRecord = writer.create(entry)

    protected open fun nextBelegNr(cashBookId: Long): String = writer.nextBelegNr(cashBookId)

    @BeforeEach
    fun setUpContract() {
        engine = newEngine()
        records = KassenbuchRecordRepositoryImpl(engine)
        writer = KassenbuchEntryWriter(records, CashBookRecordRepositoryImpl(engine) { NOW }, paymentTypes) { NOW }
        execute("INSERT INTO shop_info (shop_id) VALUES (1)")
        execute("INSERT INTO shop_info (shop_id) VALUES (2)")
        execute("INSERT INTO employees (employee_id) VALUES ('$EMPLOYEE')")
        execute("INSERT INTO payment_type (id) VALUES (4)")
        book(id = 1, shopId = 1, name = "Ladenkasse", fiscal = true)
        book(id = 2, shopId = 1, name = "Tresor", fiscal = false)
        book(id = 3, shopId = 2, name = "Ladenkasse", fiscal = true)
        header(id = 50, bookId = 1, belegNr = "2026-03-0005", balance = "100.0000")
    }

    @AfterEach
    fun closeEngine() {
        engine.close()
        afterEngineClosed()
    }

    protected fun <T> inTransaction(block: () -> T): T = runBlocking { engine.transactor.run(write = true, block = block) }

    private fun execute(sql: String) = inTransaction { engine.driver.execute(null, sql, 0) }

    private fun LocalDateTime.literal(): String = "'${LocalDateTimeTextAdapter.encode(this)}'"

    private fun book(
        id: Long,
        shopId: Long,
        name: String,
        fiscal: Boolean,
    ) = execute(
        "INSERT INTO cash_book (id, shop_id, \"name\", is_fiscal, datev_account, created_at) " +
            "VALUES ($id, $shopId, '$name', ${if (fiscal) "TRUE" else "FALSE"}, '1000', ${LocalDateTime(2026, 3, 1, 0, 0).literal()})",
    )

    private fun header(
        id: Long,
        bookId: Long,
        belegNr: String,
        balance: String,
        shopId: Long = 1,
    ) = execute(
        "INSERT INTO kassenbuch_header (id, shop_id, cash_book_id, employee_id, entry_type, beleg_nr, beleg_datum, belegtext, " +
            "waehrung, total_amount, current_balance, tse_signing_status, is_locked, is_zbon_aggregate, created_at) VALUES " +
            "($id, $shopId, $bookId, '$EMPLOYEE', 'CASH_DEPOSIT', '$belegNr', '01.03.2026', 'Wechselgeld', 'EUR', '$balance', " +
            "'$balance', 'PENDING', FALSE, FALSE, ${LocalDateTime(2026, 3, 1, 8, 0).literal()})",
    )

    private fun headerCount(): Long =
        inTransaction {
            engine.driver
                .executeQuery(
                    null,
                    "SELECT COUNT(*) FROM kassenbuch_header",
                    { cursor ->
                        cursor.next()
                        app.cash.sqldelight.db.QueryResult
                            .Value(cursor.getLong(0)!!)
                    },
                    0,
                ).value
        }

    private fun entry(
        cashBookId: Long? = null,
        belegNr: String = "2026-03-0006",
        shopId: Long = 1,
        counterpartyBookId: Long? = null,
        correctsHeaderId: Long? = null,
        belegDatum: String = "03.03.2026",
        status: TseSigningStatus = TseSigningStatus.PENDING,
        lines: List<NewKassenbuchLine> = listOf(line("20.00")),
    ) = NewKassenbuchEntry(
        shopId = shopId,
        cashBookId = cashBookId,
        counterpartyBookId = counterpartyBookId,
        transferId = null,
        employeeId = UUID.fromString(EMPLOYEE),
        entryType = KassenbuchEntryType.CASH_DEPOSIT,
        belegNr = belegNr,
        belegDatum = belegDatum,
        belegtext = "Wechselgeld",
        waehrung = "EUR",
        bu = null,
        kost1 = null,
        kost2 = null,
        nachricht = null,
        lateBookingReason = null,
        correctsHeaderId = correctsHeaderId,
        correctionRole = correctsHeaderId?.let { CorrectionRole.REVERSAL },
        isZbonAggregate = false,
        tseSigningStatus = status,
        lines = lines,
    )

    private fun line(
        amount: String,
        paymentTypeId: Long? = null,
    ) = NewKassenbuchLine(BigDecimal(amount), "0", null, null, null, KassenbuchLineKind.STANDARD, paymentTypeId)

    @Test
    fun `create resolves a null book to the fiscal book`() {
        val stored = inTransaction { create(entry(cashBookId = null)) }

        assertEquals(1L, stored.cashBookId)
        assertEquals(1L, stored.shopId)
        assertEquals("20.0000", stored.totalAmount.toPlainString())
        assertEquals("120.0000", stored.currentBalance.toPlainString(), "chained off entry 50 of the fiscal book")
        assertEquals(NOW, stored.createdAt)
        assertEquals(TseSigningStatus.PENDING, stored.tseSigningStatus)
        assertEquals("2026-03-0006", stored.belegNr)

        val other = inTransaction { create(entry(cashBookId = null, shopId = 2)) }
        assertEquals(3L, other.cashBookId, "shop 2's own fiscal book")
        assertEquals("20.0000", other.currentBalance.toPlainString(), "a book with no entry starts at zero")
    }

    @Test
    fun `create chains the balance in the named book and numbers the lines`() {
        val first = inTransaction { create(entry(cashBookId = 2, status = TseSigningStatus.NOT_APPLICABLE, lines = listOf(line("30.00"), line("-4.50")))) }
        val second =
            inTransaction {
                create(entry(cashBookId = 2, belegNr = "2026-03-0007", status = TseSigningStatus.NOT_APPLICABLE, lines = listOf(line("-0.25"))))
            }

        assertEquals(2L, first.cashBookId)
        assertEquals(listOf("25.5000", "25.5000"), listOf(first.totalAmount, first.currentBalance).map { it.toPlainString() })
        assertEquals(listOf("-0.2500", "25.2500"), listOf(second.totalAmount, second.currentBalance).map { it.toPlainString() })
        assertEquals(TseSigningStatus.NOT_APPLICABLE, first.tseSigningStatus)
        val lines = inTransaction { records.linesOf(listOf(first.id)) }.getValue(first.id)
        assertEquals(listOf(0, 1), lines.map { it.lineNumber })
        assertEquals(listOf("30.0000", "25.5000"), lines.map { it.subBalance.toPlainString() })
        assertEquals("100.0000", inTransaction { records.findHeader(50) }!!.currentBalance.toPlainString(), "the fiscal book is untouched")
    }

    @Test
    fun `an unknown counterparty, corrected header or payment type is stored NULL`() {
        val unknown =
            inTransaction { create(entry(counterpartyBookId = 99, correctsHeaderId = 999, lines = listOf(line("1.00", paymentTypeId = 77), line("2.00")))) }

        assertNull(unknown.counterpartyBookId)
        assertNull(unknown.correctsHeaderId)
        assertEquals(CorrectionRole.REVERSAL, unknown.correctionRole, "the role is stored as given")
        assertEquals(listOf(null, null), inTransaction { records.linesOf(listOf(unknown.id)) }.getValue(unknown.id).map { it.paymentTypeId })

        val known =
            inTransaction {
                create(
                    entry(belegNr = "2026-03-0007", counterpartyBookId = 2, correctsHeaderId = 50, lines = listOf(line("1.00", paymentTypeId = 4))),
                )
            }

        assertEquals(2L, known.counterpartyBookId)
        assertEquals(50L, known.correctsHeaderId)
        assertEquals(listOf(4L), inTransaction { records.linesOf(listOf(known.id)) }.getValue(known.id).map { it.paymentTypeId })
    }

    @Test
    fun `an invalid belegDatum is refused with the entity's message`() {
        listOf("2026-03-03", "31.02.2026", "3.3.2026", "03.03.26", "03-03-2026").forEach { belegDatum ->
            val refused = assertFailsWith<IllegalArgumentException> { inTransaction { create(entry(belegDatum = belegDatum)) } }
            assertEquals("Invalid belegDatum format, valid format: DD.MM.YYYY", refused.message, belegDatum)
        }
        assertEquals(1L, headerCount(), "nothing written")
    }

    @Test
    fun `an unknown cash book is refused`() {
        val refused = assertFailsWith<IllegalStateException> { inTransaction { create(entry(cashBookId = 99)) } }

        assertEquals("Cash book 99 not found", refused.message)
        assertEquals(1L, headerCount(), "nothing written")
    }

    @Test
    fun `nextBelegNr follows the book's own series`() {
        header(id = 51, bookId = 2, belegNr = "2026-03-0002", balance = "1.0000")
        header(id = 52, bookId = 1, belegNr = "2026-02-0009", balance = "100.0000")
        header(id = 53, bookId = 3, shopId = 2, belegNr = "2026-03-0011", balance = "1.0000")

        assertEquals("2026-03-0006", inTransaction { nextBelegNr(1) })
        assertEquals("2026-03-0003", inTransaction { nextBelegNr(2) })
        assertEquals("2026-03-0012", inTransaction { nextBelegNr(3) })
        assertEquals("2026-03-0001", inTransaction { nextBelegNr(99) }, "a book with no number this month")
    }

    @Test
    fun `payment types are read once, and only when a line names one`() {
        inTransaction { create(entry(lines = listOf(line("1.00"), line("2.00")))) }
        val withoutType = paymentTypes.reads
        inTransaction {
            create(
                entry(
                    belegNr = "2026-03-0007",
                    lines = listOf(line("1.00", paymentTypeId = 4), line("2.00", paymentTypeId = 77), line("3.00", paymentTypeId = 4)),
                ),
            )
        }

        assertEquals(0, withoutType)
        assertEquals(1, paymentTypes.reads, "one read for three lines")
    }

    protected companion object {
        const val EMPLOYEE = "6f1c2b9e-3a4d-4e5f-8a7b-9c0d1e2f3a4b"
        val NOW = LocalDateTime(2026, 3, 3, 12, 0, 0, 250_000_000)
    }
}
