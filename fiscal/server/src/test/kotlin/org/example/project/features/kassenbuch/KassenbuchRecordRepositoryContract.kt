package org.example.project.features.kassenbuch

import app.cash.sqldelight.db.QueryResult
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
import org.example.project.features.kassenbuch.domain.models.KassenbuchEntryFilter
import org.example.project.features.kassenbuch.domain.models.KassenbuchHeaderRecord
import org.example.project.features.kassenbuch.domain.models.KassenbuchLineItemRecord
import org.example.project.features.kassenbuch.domain.models.KassenbuchLinkSummaryRecord
import org.example.project.features.kassenbuch.domain.models.KassenbuchSigningBook
import org.example.project.features.kassenbuch.domain.models.NewKassenbuchEntry
import org.example.project.features.kassenbuch.domain.models.NewKassenbuchLine
import org.example.project.features.kassenbuch.domain.repository.KassenbuchRecordRepository
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import java.math.BigDecimal
import java.util.UUID
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Behaviour [KassenbuchRecordRepositoryImpl] must show on every engine. Subclasses supply a fresh, empty database with
 * the fiscal schema per test through [newEngine]. Fixture rows are inserted with raw SQL into the fiscal tables and
 * their stubs (shops 1 and 2; books 1 Ladenkasse and 2 Tresor of shop 1, book 3 of shop 2); every call runs inside the
 * engine's own transaction, as the services run it.
 */
abstract class KassenbuchRecordRepositoryContract {
    abstract fun newEngine(): DatabaseEngine

    /** Cleanup that must run once the engine is closed (deleting a database file). */
    protected open fun afterEngineClosed() = Unit

    /** True on the PostgreSQL leg, whose `LOWER` folds non-ASCII letters too (question 4 of the slice-3 plan). */
    protected open val isPostgres: Boolean = false

    protected open fun newRepository(engine: DatabaseEngine): KassenbuchRecordRepository = KassenbuchRecordRepositoryImpl(engine)

    private lateinit var engine: DatabaseEngine
    private lateinit var repository: KassenbuchRecordRepository

    @BeforeEach
    fun setUpContract() {
        engine = newEngine()
        repository = newRepository(engine)
        execute("INSERT INTO shop_info (shop_id) VALUES (1)")
        execute("INSERT INTO shop_info (shop_id) VALUES (2)")
        execute("INSERT INTO employees (employee_id) VALUES ('$EMPLOYEE')")
        execute("INSERT INTO payment_type (id) VALUES (4)")
        // kassenbuch_header.linked_document_id references documents (a key-only stub here): one row per id the cases link.
        listOf(501, 502, 503, 504, 600, 601, 1100, 5000).forEach { execute("INSERT INTO documents (id) VALUES ($it)") }
        book(id = 1, shopId = 1, name = "Ladenkasse", fiscal = true)
        book(id = 2, shopId = 1, name = "Tresor", fiscal = false)
        book(id = 3, shopId = 2, name = "Fremdkasse", fiscal = true)
        execute("INSERT INTO tse_transaction (id) VALUES (7)")
        execute("INSERT INTO tse_transaction (id) VALUES (8)")
        execute(
            "INSERT INTO zbon (zbon_id, shop_info_id, employee_id, start_time, end_time, cancelled_amount, " +
                "total_pos_revenue, opening_balance, expenses, cash_revenue, closing_balance, created_at) VALUES " +
                "(1, 1, '$EMPLOYEE', ${at(2026, 3, 3, 8, 0).literal()}, ${at(2026, 3, 3, 22, 0).literal()}, '0.0000', " +
                "'0.0000', '0.0000', '0.0000', '0.0000', '0.0000', ${at(2026, 3, 3, 22, 0).literal()})",
        )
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

    private fun Boolean.literal(): String = if (this) "TRUE" else "FALSE"

    private fun book(
        id: Long,
        shopId: Long,
        name: String,
        fiscal: Boolean,
    ) = execute(
        "INSERT INTO cash_book (id, shop_id, \"name\", is_fiscal, datev_account, created_at) " +
            "VALUES ($id, $shopId, '$name', ${fiscal.literal()}, '1000', ${at(2026, 3, 1, 0, 0).literal()})",
    )

    /** A `kassenbuch_header` row; every column the tests do not name has a plain default. */
    private data class Header(
        val id: Long,
        val bookId: Long = 1,
        val shopId: Long = 1,
        val createdAt: LocalDateTime = T0,
        val belegNr: String = "2026-03-${id.toString().padStart(4, '0')}",
        val belegtext: String = "Verkauf",
        val entryType: String = "CASH_SALE",
        val total: String = "10.0000",
        val balance: String = "10.0000",
        val counterpartyBookId: Long? = null,
        val transferId: String? = null,
        val bu: String? = null,
        val gegenkonto: String? = null,
        val kost1: String? = null,
        val kost2: String? = null,
        val nachricht: String? = null,
        val lateBookingReason: String? = null,
        val tseTransactionId: Long? = null,
        val zBonId: Long? = null,
        val status: String = "PENDING",
        val linkedDocumentId: Long? = null,
        val correctsHeaderId: Long? = null,
        val correctionRole: String? = null,
        val isLocked: Boolean = false,
        val isZbonAggregate: Boolean = false,
    )

    private fun insert(vararg headers: Header) =
        headers.forEach { h ->
            execute(
                "INSERT INTO kassenbuch_header (id, shop_id, cash_book_id, counterparty_book_id, transfer_id, employee_id, " +
                    "entry_type, beleg_nr, beleg_datum, belegtext, waehrung, bu, gegenkonto, kost1, kost2, nachricht, " +
                    "late_booking_reason, total_amount, current_balance, tse_transaction_id, zbon_id, tse_signing_status, " +
                    "linked_document_id, corrects_header_id, correction_role, is_locked, is_zbon_aggregate, created_at) VALUES (" +
                    "${h.id}, ${h.shopId}, ${h.bookId}, ${h.counterpartyBookId.literal()}, ${h.transferId.literal()}, " +
                    "'$EMPLOYEE', '${h.entryType}', '${h.belegNr}', '03.03.2026', '${h.belegtext}', 'EUR', ${h.bu.literal()}, " +
                    "${h.gegenkonto.literal()}, ${h.kost1.literal()}, ${h.kost2.literal()}, ${h.nachricht.literal()}, " +
                    "${h.lateBookingReason.literal()}, '${h.total}', '${h.balance}', ${h.tseTransactionId.literal()}, " +
                    "${h.zBonId.literal()}, '${h.status}', ${h.linkedDocumentId.literal()}, ${h.correctsHeaderId.literal()}, " +
                    "${h.correctionRole.literal()}, ${h.isLocked.literal()}, ${h.isZbonAggregate.literal()}, ${h.createdAt.literal()})",
            )
        }

    private fun line(
        id: Long,
        headerId: Long,
        lineNumber: Int,
        vorz: String = "10.00",
        kostmenge: String? = null,
        skonto: String? = null,
        subBalance: String = "10.0000",
        kind: String = "STANDARD",
        paymentTypeId: Long? = null,
    ) = execute(
        "INSERT INTO kassenbuch_line_item (id, header_id, line_number, vorz_betrag, ust_satz, belegtext, kostmenge, skonto, " +
            "sub_balance, kind, payment_type_id) VALUES ($id, $headerId, $lineNumber, '$vorz', '19', 'Zeile $id', " +
            "${kostmenge.literal()}, ${skonto.literal()}, '$subBalance', '$kind', ${paymentTypeId.literal()})",
    )

    /** One nullable column of a header, read back with raw SQL. */
    private fun linkedDocumentOf(id: Long): Long? =
        inTransaction {
            engine.driver
                .executeQuery(
                    null,
                    "SELECT linked_document_id FROM kassenbuch_header WHERE id = $id",
                    { cursor ->
                        cursor.next()
                        QueryResult.Value(cursor.getLong(0))
                    },
                    0,
                ).value
        }

    /** The header's (tse_transaction_id, tse_signing_status), read back with raw SQL. */
    private fun signingOf(id: Long): Pair<Long?, String?> =
        inTransaction {
            engine.driver
                .executeQuery(
                    null,
                    "SELECT tse_transaction_id, tse_signing_status FROM kassenbuch_header WHERE id = $id",
                    { cursor ->
                        cursor.next()
                        QueryResult.Value(cursor.getLong(0) to cursor.getString(1))
                    },
                    0,
                ).value
        }

    private fun filter(
        cashBookIds: List<Long>? = null,
        from: LocalDateTime = at(2026, 3, 1, 0, 0),
        toExclusive: LocalDateTime = at(2026, 4, 1, 0, 0),
        unlinkedOnly: Boolean = false,
        shopId: Long = 1,
    ) = KassenbuchEntryFilter(shopId, cashBookIds, from, toExclusive, unlinkedOnly)

    private fun List<KassenbuchHeaderRecord>.ids() = map { it.id }

    // --- single rows and their columns ---

    @Test
    fun `findHeader returns every column as stored`() {
        insert(Header(id = 10, entryType = "CASH_EXPENSE", total = "-11.9000", balance = "88.1000"))
        insert(
            Header(
                id = 11,
                createdAt = at(2026, 3, 3, 16, 10, 0, 123_456),
                belegNr = "2026-03-0011",
                belegtext = "Storno Büromaterial",
                entryType = "CASH_DEPOSIT",
                total = "11.9000",
                balance = "100.0000",
                counterpartyBookId = 2,
                transferId = "3f2a5c1e-0b7d-4e8a-9c6f-1d2e3f4a5b6c",
                bu = "9",
                gegenkonto = "4980",
                kost1 = "K1",
                kost2 = "K2",
                nachricht = "Rückbuchung",
                lateBookingReason = "Nachgetragen",
                tseTransactionId = 7,
                zBonId = 1,
                status = "SIGNED",
                linkedDocumentId = 501,
                correctsHeaderId = 10,
                correctionRole = "REVERSAL",
                isLocked = true,
                isZbonAggregate = true,
            ),
        )

        val expected =
            KassenbuchHeaderRecord(
                id = 11,
                shopId = 1,
                cashBookId = 1,
                counterpartyBookId = 2,
                transferId = "3f2a5c1e-0b7d-4e8a-9c6f-1d2e3f4a5b6c",
                employeeId = UUID.fromString(EMPLOYEE),
                entryType = KassenbuchEntryType.CASH_DEPOSIT,
                belegNr = "2026-03-0011",
                belegDatum = "03.03.2026",
                belegtext = "Storno Büromaterial",
                waehrung = "EUR",
                bu = "9",
                gegenkonto = "4980",
                kost1 = "K1",
                kost2 = "K2",
                nachricht = "Rückbuchung",
                lateBookingReason = "Nachgetragen",
                totalAmount = BigDecimal("11.9000"),
                currentBalance = BigDecimal("100.0000"),
                tseTransactionId = 7,
                zBonId = 1,
                tseSigningStatus = TseSigningStatus.SIGNED,
                linkedDocumentId = 501,
                correctsHeaderId = 10,
                correctionRole = CorrectionRole.REVERSAL,
                isLocked = true,
                isZbonAggregate = true,
                createdAt = at(2026, 3, 3, 16, 10, 0, 123_456),
            )
        assertEquals(expected, inTransaction { repository.findHeader(11) })
        assertNull(inTransaction { repository.findHeader(99) })

        val original = inTransaction { repository.findHeader(10) }!!
        assertNull(original.correctionRole)
        assertNull(original.correctsHeaderId)
        assertNull(original.transferId)
        assertFalse(original.isLocked)
        assertFalse(original.isZbonAggregate)
        assertEquals(TseSigningStatus.PENDING, original.tseSigningStatus)

        val found = inTransaction { repository.findHeaders(listOf(10, 11, 99)) }
        assertEquals(setOf(10L, 11L), found.keys)
        assertEquals(expected, found[11])
        assertTrue(inTransaction { repository.findHeaders(emptyList()) }.isEmpty())
    }

    @Test
    fun `decimals come back at the column scale, negatives included`() {
        insert(Header(id = 1, total = "-11.9000", balance = "0.0000"))
        line(id = 21, headerId = 1, lineNumber = 0, vorz = "-0.40", kostmenge = "1.0000", skonto = "0.00", subBalance = "-0.4000")
        line(id = 22, headerId = 1, lineNumber = 1, vorz = "-11.50", subBalance = "-11.9000")

        val header = inTransaction { repository.findHeader(1) }!!
        assertEquals("-11.9000", header.totalAmount.toPlainString())
        assertEquals("0.0000", header.currentBalance.toPlainString())

        val (first, second) = inTransaction { repository.linesOf(listOf(1L)) }.getValue(1)
        assertEquals("-0.40", first.vorzBetrag.toPlainString())
        assertEquals("1.0000", first.kostmenge?.toString())
        assertEquals("0.00", first.skonto?.toString())
        assertEquals("-0.4000", first.subBalance.toPlainString())
        assertEquals("-11.50", second.vorzBetrag.toPlainString())
        assertNull(second.kostmenge)
        assertNull(second.skonto)
        assertEquals("-11.9000", second.subBalance.toPlainString())
    }

    @Test
    fun `a decimal stored below the column scale reads back padded to it`() {
        insert(Header(id = 1, total = "10.5", balance = "-3"))
        line(id = 21, headerId = 1, lineNumber = 0, vorz = "-0.4", kostmenge = "1", skonto = "0", subBalance = "7.25")

        val header = inTransaction { repository.findHeader(1) }!!
        assertEquals("10.5000", header.totalAmount.toPlainString())
        assertEquals("-3.0000", header.currentBalance.toPlainString())

        val line = inTransaction { repository.linesOf(listOf(1L)) }.getValue(1).single()
        assertEquals("-0.40", line.vorzBetrag.toPlainString())
        assertEquals("1.0000", line.kostmenge?.toString())
        assertEquals("0.00", line.skonto?.toString())
        assertEquals("7.2500", line.subBalance.toPlainString())
    }

    @Test
    fun `linesOf groups by header in line-id order`() {
        insert(Header(id = 1), Header(id = 2), Header(id = 3))
        // Line 22 is inserted before line 21 and carries the lower line number: neither insertion (heap) order nor
        // line_number order gives what is returned, only line-id order does.
        line(id = 22, headerId = 1, lineNumber = 0)
        line(id = 21, headerId = 1, lineNumber = 1, kind = "NON_CASH_PAYMENT", paymentTypeId = 4)
        line(id = 23, headerId = 2, lineNumber = 0)

        val lines = inTransaction { repository.linesOf(listOf(1L, 2L, 3L, 99L)) }

        assertEquals(setOf(1L, 2L), lines.keys)
        assertEquals(listOf(21L, 22L), lines.getValue(1).map { it.id })
        assertEquals(listOf(23L), lines.getValue(2).map { it.id })
        assertEquals(
            KassenbuchLineItemRecord(
                id = 21,
                headerId = 1,
                lineNumber = 1,
                vorzBetrag = BigDecimal("10.00"),
                ustSatz = "19",
                belegtext = "Zeile 21",
                kostmenge = null,
                skonto = null,
                subBalance = BigDecimal("10.0000"),
                kind = KassenbuchLineKind.NON_CASH_PAYMENT,
                paymentTypeId = 4,
            ),
            lines.getValue(1).first(),
        )
        assertTrue(inTransaction { repository.linesOf(emptyList()) }.isEmpty())
    }

    // --- orders, ranges, book selection ---

    @Test
    fun `entries sharing a created_at come id-ordered within it`() {
        val shared = at(2026, 3, 3, 22, 0)
        // Inserted out of id order, so a read without an id tie-break would show it.
        insert(Header(id = 3, createdAt = shared), Header(id = 1, createdAt = shared), Header(id = 2, createdAt = shared))
        insert(Header(id = 4, createdAt = at(2026, 3, 4, 9, 0)))

        assertEquals(listOf(4L, 3L, 2L, 1L), inTransaction { repository.entriesCreatedBetween(filter()) }.ids())
        assertEquals(listOf(4L, 3L, 2L, 1L), inTransaction { repository.search(1, "verkauf", null, 10) }.ids())
        assertEquals(listOf(4L, 3L, 2L, 1L), inTransaction { repository.recent(1, null, 10) }.ids())
        assertEquals(
            listOf(1L, 2L, 3L, 4L),
            inTransaction { repository.entriesInWindow(at(2026, 3, 1, 0, 0), at(2026, 4, 1, 0, 0), 1) }.ids(),
        )
    }

    @Test
    fun `a date range includes both edge days and excludes the next midnight`() {
        insert(
            Header(id = 1, createdAt = at(2026, 2, 28, 23, 59, 59, 999_999)),
            Header(id = 2, createdAt = at(2026, 3, 1, 0, 0)),
            Header(id = 3, createdAt = at(2026, 3, 3, 23, 59, 59, 999_999)),
            Header(id = 4, createdAt = at(2026, 3, 4, 0, 0)),
        )

        val range = filter(from = at(2026, 3, 1, 0, 0), toExclusive = at(2026, 3, 4, 0, 0))

        assertEquals(listOf(3L, 2L), inTransaction { repository.entriesCreatedBetween(range) }.ids())
    }

    @Test
    fun `an empty book selection is honoured literally`() {
        insert(Header(id = 1, bookId = 1), Header(id = 2, bookId = 2), Header(id = 3, bookId = 3, shopId = 2))

        assertEquals(emptyList(), inTransaction { repository.entriesCreatedBetween(filter(cashBookIds = emptyList())) })
        assertEquals(emptyList(), inTransaction { repository.search(1, "verkauf", emptyList(), 10) })
        assertEquals(listOf(2L, 1L), inTransaction { repository.entriesCreatedBetween(filter(cashBookIds = null)) }.ids())
        assertEquals(listOf(2L, 1L), inTransaction { repository.search(1, "verkauf", null, 10) }.ids())
        assertEquals(listOf(2L), inTransaction { repository.entriesCreatedBetween(filter(cashBookIds = listOf(2))) }.ids())
        assertEquals(listOf(1L), inTransaction { repository.search(1, "verkauf", listOf(1), 10) }.ids())
    }

    @Test
    fun `a foreign shop's book reads as empty`() {
        insert(Header(id = 1, bookId = 1, balance = "10.0000"), Header(id = 3, bookId = 3, shopId = 2, balance = "77.0000"))

        assertEquals(emptyList(), inTransaction { repository.entriesCreatedBetween(filter(cashBookIds = listOf(3))) })
        assertEquals(emptyList(), inTransaction { repository.search(1, "verkauf", listOf(3), 10) })
        assertEquals(emptyList(), inTransaction { repository.recent(1, 3, 10) })
        assertEquals(BigDecimal.ZERO, inTransaction { repository.currentBalance(1, 3) })
        assertEquals(BigDecimal("77.0000"), inTransaction { repository.currentBalance(2, 3) })
    }

    @Test
    fun `a book list over 500 ids is chunked and merged in order`() {
        insert(
            Header(id = 1, bookId = 1, createdAt = at(2026, 3, 2, 9, 0)),
            Header(id = 2, bookId = 2, createdAt = at(2026, 3, 2, 10, 0)),
            Header(id = 3, bookId = 1, createdAt = at(2026, 3, 2, 11, 0)),
            Header(id = 4, bookId = 2, createdAt = at(2026, 3, 2, 12, 0)),
        )
        // Book 2 lands in the first chunk, book 1 in the second.
        val books = listOf(2L) + (1000L until 1500L) + listOf(1L)

        assertEquals(listOf(4L, 3L, 2L, 1L), inTransaction { repository.entriesCreatedBetween(filter(cashBookIds = books)) }.ids())
        assertEquals(listOf(4L, 3L, 2L), inTransaction { repository.search(1, "verkauf", books, 3) }.ids())
    }

    @Test
    fun `unlinkedOnly keeps only entries without a document`() {
        insert(Header(id = 1, linkedDocumentId = 501), Header(id = 2))

        assertEquals(listOf(2L), inTransaction { repository.entriesCreatedBetween(filter(unlinkedOnly = true)) }.ids())
        assertEquals(listOf(2L, 1L), inTransaction { repository.entriesCreatedBetween(filter(unlinkedOnly = false)) }.ids())
    }

    // --- search ---

    @Test
    fun `an upper-case term matches on both engines`() {
        insert(
            Header(id = 1, belegNr = "2026-03-0001", belegtext = "Büromaterial"),
            Header(id = 2, belegNr = "2026-03-0002", belegtext = "PORTO Brief"),
        )

        assertEquals(listOf(2L), inTransaction { repository.search(1, "PORTO", null, 10) }.ids())
        assertEquals(listOf(2L), inTransaction { repository.search(1, "Porto", null, 10) }.ids())
        assertEquals(listOf(1L), inTransaction { repository.search(1, "BÜRO", null, 10) }.ids())
    }

    @Test
    fun `search folds ASCII case on both engines`() {
        insert(
            Header(id = 1, belegNr = "2026-03-0001", belegtext = "Büromaterial"),
            Header(id = 2, belegNr = "2026-03-0002", belegtext = "PORTO Brief"),
            Header(id = 3, belegNr = "2026-03-0003", belegtext = "Porto Paket"),
        )

        assertEquals(listOf(3L, 2L), inTransaction { repository.search(1, "porto", null, 10) }.ids())
        assertEquals(listOf(3L), inTransaction { repository.search(1, "porto", null, 1) }.ids())
        assertEquals(listOf(1L), inTransaction { repository.search(1, "büro", null, 10) }.ids())
        assertEquals(listOf(2L), inTransaction { repository.search(1, "03-0002", null, 10) }.ids())
        assertEquals(emptyList(), inTransaction { repository.search(1, "xyz", null, 10) })
        assertEquals(emptyList(), inTransaction { repository.search(2, "porto", null, 10) })
    }

    /**
     * Upper-case non-ASCII text folds on PostgreSQL only: SQLite's `LOWER` folds ASCII alone, so this case
     * does not hold there. Accepted until SQLite ships (slice-3 plan, question 4).
     */
    @Test
    fun `search folds umlaut case`() {
        assumeTrue(isPostgres)
        insert(Header(id = 1, belegtext = "ÜBERWEISUNG Bank"))

        assertEquals(listOf(1L), inTransaction { repository.search(1, "überweisung", null, 10) }.ids())
    }

    // --- recent and balances ---

    @Test
    fun `recent is newest id first and limited`() {
        insert(
            Header(id = 1, bookId = 1, createdAt = at(2026, 3, 4, 9, 0)),
            Header(id = 2, bookId = 2, createdAt = at(2026, 3, 3, 9, 0)),
            Header(id = 3, bookId = 1, createdAt = at(2026, 3, 2, 9, 0)),
            Header(id = 4, bookId = 1, createdAt = at(2026, 3, 1, 9, 0)),
        )

        assertEquals(listOf(4L, 3L, 2L), inTransaction { repository.recent(1, null, 3) }.ids())
        assertEquals(listOf(4L, 3L, 1L), inTransaction { repository.recent(1, 1, 10) }.ids())
        assertEquals(listOf(2L), inTransaction { repository.recent(1, 2, 10) }.ids())
    }

    @Test
    fun `currentBalance and balanceBefore take the newest id, not the newest created_at`() {
        insert(
            Header(id = 1, bookId = 1, createdAt = at(2026, 3, 2, 12, 0), balance = "100.0000"),
            Header(id = 2, bookId = 1, createdAt = at(2026, 3, 2, 9, 0), balance = "50.0000"),
            Header(id = 3, bookId = 2, createdAt = at(2026, 3, 2, 13, 0), balance = "7.0000"),
        )

        assertEquals(BigDecimal("50.0000"), inTransaction { repository.currentBalance(1, 1) })
        assertEquals(BigDecimal("7.0000"), inTransaction { repository.currentBalance(1, 2) })
        assertEquals(BigDecimal("50.0000"), inTransaction { repository.balanceBefore(at(2026, 3, 3, 0, 0), 1) })
        assertEquals(BigDecimal("50.0000"), inTransaction { repository.balanceBefore(at(2026, 3, 2, 10, 0), 1) })
        assertEquals(BigDecimal.ZERO, inTransaction { repository.balanceBefore(at(2026, 3, 2, 9, 0), 1) })
        assertEquals(BigDecimal.ZERO, inTransaction { repository.currentBalance(2, 2) })
    }

    @Test
    fun `countUndocumentedInWindow spans every book`() {
        val start = at(2026, 3, 1, 0, 0)
        val end = at(2026, 4, 1, 0, 0)
        insert(
            Header(id = 1, bookId = 1, createdAt = start),
            Header(id = 2, bookId = 2, createdAt = at(2026, 3, 15, 12, 0)),
            Header(id = 3, bookId = 3, shopId = 2, createdAt = at(2026, 3, 15, 12, 0)),
            Header(id = 4, bookId = 1, createdAt = at(2026, 3, 15, 12, 0), linkedDocumentId = 501),
            Header(id = 5, bookId = 1, createdAt = end),
            Header(id = 6, bookId = 1, createdAt = at(2026, 2, 28, 23, 59, 59, 999_999)),
        )

        assertEquals(3, inTransaction { repository.countUndocumentedInWindow(start, end) })
    }

    // --- corrections and transfers ---

    @Test
    fun `hasReversal only for REVERSAL rows`() {
        insert(Header(id = 1), Header(id = 2, correctsHeaderId = 1, correctionRole = "RE_ENTRY"))

        assertFalse(inTransaction { repository.hasReversal(1) })

        insert(Header(id = 3, correctsHeaderId = 1, correctionRole = "REVERSAL"))

        assertTrue(inTransaction { repository.hasReversal(1) })
        assertFalse(inTransaction { repository.hasReversal(3) })
        assertFalse(inTransaction { repository.hasReversal(99) })
    }

    @Test
    fun `correctionsOf is id-ordered`() {
        insert(Header(id = 1))
        // Inserted out of id order, so a read without ORDER BY id would show it.
        insert(Header(id = 5, correctsHeaderId = 1, correctionRole = "RE_ENTRY"))
        insert(Header(id = 3, correctsHeaderId = 1, correctionRole = "REVERSAL"))
        insert(Header(id = 4))

        assertEquals(listOf(3L, 5L), inTransaction { repository.correctionsOf(1) }.ids())
        assertEquals(emptyList(), inTransaction { repository.correctionsOf(4) })
    }

    @Test
    fun `transferLegIds groups both legs`() {
        insert(
            Header(id = 1, bookId = 1, transferId = "transfer-a", counterpartyBookId = 2),
            Header(id = 2, bookId = 2, transferId = "transfer-a", counterpartyBookId = 1),
            Header(id = 3, bookId = 1, transferId = "transfer-b"),
            Header(id = 4, bookId = 1),
        )

        assertEquals(
            mapOf("transfer-a" to listOf(1L, 2L), "transfer-b" to listOf(3L)),
            inTransaction { repository.transferLegIds(listOf("transfer-a", "transfer-b", "transfer-none")) },
        )
        assertTrue(inTransaction { repository.transferLegIds(emptyList()) }.isEmpty())
    }

    // --- book-level reads ---

    @Test
    fun `hasEntriesInBook and hasUnlockedEntriesInBook`() {
        insert(Header(id = 1, bookId = 1, isLocked = true))

        assertTrue(inTransaction { repository.hasEntriesInBook(1) })
        assertFalse(inTransaction { repository.hasEntriesInBook(2) })
        assertFalse(inTransaction { repository.hasUnlockedEntriesInBook(1) })
        assertFalse(inTransaction { repository.hasUnlockedEntriesInBook(2) })

        insert(Header(id = 2, bookId = 1, isLocked = false))

        assertTrue(inTransaction { repository.hasUnlockedEntriesInBook(1) })
    }

    @Test
    fun `hasUnlockedEntries and hasUnlockedFiscalEntries span every shop`() {
        assertFalse(inTransaction { repository.hasUnlockedEntries() }, "no entry at all")
        assertFalse(inTransaction { repository.hasUnlockedFiscalEntries() })

        insert(Header(id = 1, bookId = 1, isLocked = true))
        assertFalse(inTransaction { repository.hasUnlockedEntries() }, "a locked entry is not open")
        assertFalse(inTransaction { repository.hasUnlockedFiscalEntries() })

        insert(Header(id = 2, bookId = 2))
        assertTrue(inTransaction { repository.hasUnlockedEntries() }, "an unlocked Tresor entry is open on all books")
        assertFalse(inTransaction { repository.hasUnlockedFiscalEntries() }, "but not on a fiscal book")

        insert(Header(id = 3, bookId = 3, shopId = 2))
        assertTrue(inTransaction { repository.hasUnlockedFiscalEntries() }, "another shop's fiscal book counts")
    }

    @Test
    fun `firstUnlockedBookId names the book of the lowest-id unlocked entry`() {
        assertNull(inTransaction { repository.firstUnlockedBookId() })

        insert(Header(id = 30, bookId = 1), Header(id = 10, bookId = 1, isLocked = true), Header(id = 20, bookId = 3, shopId = 2))
        // Rewrite the lowest unlocked row last, so a heap scan on Postgres does not return id order by accident.
        execute("UPDATE kassenbuch_header SET belegtext = 'Verkauf' WHERE id = 20")
        assertEquals(3L, inTransaction { repository.firstUnlockedBookId() })

        insert(Header(id = 15, bookId = 2))
        assertEquals(2L, inTransaction { repository.firstUnlockedBookId() })
    }

    @Test
    fun `earliestCreatedAtInBook`() {
        insert(
            Header(id = 1, bookId = 1, createdAt = at(2026, 3, 5, 9, 0)),
            Header(id = 2, bookId = 1, createdAt = at(2026, 3, 2, 8, 30, 15, 250_000)),
            Header(id = 3, bookId = 2, createdAt = at(2026, 2, 1, 0, 0)),
        )

        assertEquals(at(2026, 3, 2, 8, 30, 15, 250_000), inTransaction { repository.earliestCreatedAtInBook(1) })
        assertNull(inTransaction { repository.earliestCreatedAtInBook(3) })
    }

    @Test
    fun `earliestUnlockedCreatedAt spans every book and skips locked entries`() {
        assertNull(inTransaction { repository.earliestUnlockedCreatedAt() })

        insert(
            Header(id = 1, bookId = 1, createdAt = at(2026, 3, 5, 9, 0)),
            Header(id = 2, bookId = 1, createdAt = at(2026, 1, 1, 0, 0), isLocked = true),
            Header(id = 3, bookId = 3, shopId = 2, createdAt = at(2026, 3, 2, 8, 30, 15, 250_000)),
        )

        assertEquals(at(2026, 3, 2, 8, 30, 15, 250_000), inTransaction { repository.earliestUnlockedCreatedAt() })
    }

    @Test
    fun `lastLockedInBooks takes the highest-id locked entry of the named books only`() {
        insert(
            Header(id = 10, bookId = 1, isLocked = true, balance = "5.0000"),
            Header(id = 30, bookId = 1, isLocked = true, balance = "7.5000"),
            Header(id = 40, bookId = 1),
            Header(id = 50, bookId = 2, isLocked = true, balance = "99.0000"),
            Header(id = 20, bookId = 3, shopId = 2, isLocked = true, balance = "3.0000"),
        )
        // Rewrite the expected row first in a heap scan on Postgres, so DESC id order is not met by accident.
        execute("UPDATE kassenbuch_header SET belegtext = 'Verkauf' WHERE id = 10")

        val last = assertNotNull(inTransaction { repository.lastLockedInBooks(listOf(1L, 3L)) })
        assertEquals(30L, last.id)
        assertEquals(BigDecimal("7.5000"), last.currentBalance)
        assertEquals(20L, inTransaction { repository.lastLockedInBooks(listOf(3L)) }?.id)
        assertEquals(30L, inTransaction { repository.lastLockedInBooks(listOf(3L) + (1000L until 1600L) + listOf(1L)) }?.id, "chunked")
        assertNull(inTransaction { repository.lastLockedInBooks(emptyList()) })
        assertNull(inTransaction { repository.lastLockedInBooks(listOf(777L)) })
    }

    // --- document links ---

    @Test
    fun `linkSummaries and linkedAmong name only linked documents`() {
        insert(
            Header(id = 1, belegNr = "2026-03-0001", belegtext = "Büromaterial", total = "-12.3400", linkedDocumentId = 600),
            Header(id = 2, belegNr = "2026-03-0002", belegtext = "Porto", total = "-4.5000", linkedDocumentId = 1100),
            Header(id = 3, linkedDocumentId = 5000),
        )
        // 501 ids: document 1100 lands in the second chunk.
        val documents = (600L..1100L).toList()

        assertEquals(
            mapOf(
                600L to KassenbuchLinkSummaryRecord(1, 600, "2026-03-0001", "Büromaterial", "03.03.2026", BigDecimal("-12.3400")),
                1100L to KassenbuchLinkSummaryRecord(2, 1100, "2026-03-0002", "Porto", "03.03.2026", BigDecimal("-4.5000")),
            ),
            inTransaction { repository.linkSummaries(documents) },
        )
        assertEquals(setOf(600L, 1100L), inTransaction { repository.linkedAmong(documents) })
        assertTrue(inTransaction { repository.linkSummaries(emptyList()) }.isEmpty())
        assertTrue(inTransaction { repository.linkedAmong(emptyList()) }.isEmpty())
    }

    @Test
    fun `setLinkedDocument overwrites without a guard`() {
        insert(Header(id = 1, linkedDocumentId = 501), Header(id = 2))

        assertTrue(inTransaction { repository.setLinkedDocument(1, 502) })
        assertTrue(inTransaction { repository.setLinkedDocument(2, 503) })
        assertTrue(inTransaction { repository.setLinkedDocument(2, 503) })
        assertFalse(inTransaction { repository.setLinkedDocument(99, 504) })

        assertEquals(502L, linkedDocumentOf(1))
        assertEquals(503L, linkedDocumentOf(2))
    }

    // --- signing (moved from the former Kassenbuch signing repository contract) ---

    @Test
    fun `bookOf names the header's cash book and whether it is fiscal`() {
        insert(Header(id = 11, bookId = 1), Header(id = 12, bookId = 2))

        assertEquals(KassenbuchSigningBook(isFiscal = true, name = "Ladenkasse"), inTransaction { repository.bookOf(11) })
        assertEquals(KassenbuchSigningBook(isFiscal = false, name = "Tresor"), inTransaction { repository.bookOf(12) })
    }

    @Test
    fun `bookOf of an unknown header is null`() {
        assertNull(inTransaction { repository.bookOf(99) })
    }

    @Test
    fun `recordSigning with a transaction links it and stamps the status`() {
        insert(Header(id = 11))

        assertTrue(inTransaction { repository.recordSigning(11, 7, TseSigningStatus.SIGNED) })

        assertEquals(7L to "SIGNED", signingOf(11))
    }

    @Test
    fun `recordSigning with null keeps the link`() {
        insert(Header(id = 11, tseTransactionId = 8))

        assertTrue(inTransaction { repository.recordSigning(11, null, TseSigningStatus.QUEUED) })

        assertEquals(8L to "QUEUED", signingOf(11))
    }

    @Test
    fun `recordSigning of an unknown header is false`() {
        assertFalse(inTransaction { repository.recordSigning(99, 7, TseSigningStatus.SIGNED) })
        assertFalse(inTransaction { repository.recordSigning(99, null, TseSigningStatus.PENDING) })
    }

    // --- the write side: the Beleg-Nr series, the row writer's reads and writes, document links, locks ---

    /** The writer over this leg's repository; its clock (and every number's month) is [T0], March 2026. */
    private fun writer(): KassenbuchEntryWriter =
        KassenbuchEntryWriter(repository, CashBookRecordRepositoryImpl(engine) { T0 }, KnownPaymentTypes(setOf(4L)), { T0 })

    /** The single text column of every row of [sql], in the order the engine returns them. */
    private fun strings(sql: String): List<String?> =
        inTransaction {
            engine.driver
                .executeQuery(
                    null,
                    sql,
                    { cursor ->
                        val values = mutableListOf<String?>()
                        while (cursor.next().value) values += cursor.getString(0)
                        QueryResult.Value(values)
                    },
                    0,
                ).value
        }

    @Test
    fun `belegNrsInSeries is per book and per month prefix`() {
        insert(
            Header(id = 1, bookId = 1, belegNr = "2026-03-0002"),
            Header(id = 2, bookId = 1, belegNr = "2026-03-0001"),
            Header(id = 3, bookId = 2, belegNr = "2026-03-0007"),
            Header(id = 4, bookId = 1, belegNr = "2026-02-0009"),
            Header(id = 5, bookId = 1, belegNr = "2026-031-0005"),
            Header(id = 6, bookId = 3, shopId = 2, belegNr = "2026-03-0004"),
        )

        assertEquals(listOf("2026-03-0001", "2026-03-0002"), inTransaction { repository.belegNrsInSeries(1, "2026-03") }.sorted())
        assertEquals(listOf("2026-03-0007"), inTransaction { repository.belegNrsInSeries(2, "2026-03") })
        assertEquals(listOf("2026-02-0009"), inTransaction { repository.belegNrsInSeries(1, "2026-02") })
        assertEquals(emptyList(), inTransaction { repository.belegNrsInSeries(1, "2026-04") })
        assertEquals(listOf("2026-03-0004"), inTransaction { repository.belegNrsInSeries(3, "2026-03") })
    }

    @Test
    fun `text order of the series equals Kotlin order for same-length tails`() {
        val numbers = listOf("2026-03-0010", "2026-03-0009", "2026-03-0100", "2026-03-0001", "2026-03-9999", "2026-03-0999")
        insert(*numbers.mapIndexed { i, belegNr -> Header(id = i + 1L, belegNr = belegNr) }.toTypedArray())

        val engineOrder = strings("SELECT beleg_nr FROM kassenbuch_header WHERE cash_book_id = 1 ORDER BY beleg_nr")

        assertEquals(numbers.sorted(), engineOrder)
        assertEquals(numbers.max(), strings("SELECT MAX(beleg_nr) FROM kassenbuch_header WHERE cash_book_id = 1").single())
    }

    @Test
    fun `mixed-length tails - this engine's text MAX(beleg_nr) is the legacy maximum, not the numeric one`() {
        insert(Header(id = 1, belegNr = "2026-03-9998"), Header(id = 2, belegNr = "2026-03-9999"), Header(id = 3, belegNr = "2026-03-10000"))

        val textMax = strings("SELECT MAX(beleg_nr) FROM kassenbuch_header WHERE cash_book_id = 1 AND beleg_nr LIKE '2026-03-%'").single()

        // Base read this maximum and issued 10000 again; the new rule reads the series and no longer asks the engine.
        assertEquals("2026-03-9999", textMax)
        assertEquals("2026-03-10000", LegacyBelegNumbers.legacyNext(listOfNotNull(textMax), T0))
        assertEquals("2026-03-10001", inTransaction { writer().nextBelegNr(1) })
    }

    @Test
    fun `a month holding 9999 and 10000 gets 10001 through KassenbuchEntryWriter nextBelegNr`() {
        insert(Header(id = 1, belegNr = "2026-03-10000"), Header(id = 2, belegNr = "2026-03-9999"), Header(id = 3, bookId = 2, belegNr = "2026-03-20000"))

        assertEquals("2026-03-10001", inTransaction { writer().nextBelegNr(1) })
        assertEquals("2026-03-20001", inTransaction { writer().nextBelegNr(2) })
        assertEquals("2026-03-0001", inTransaction { writer().nextBelegNr(3) })
    }

    @Test
    fun `a non-numeric tail in the series is ignored`() {
        insert(Header(id = 1, belegNr = "2026-03-0004"), Header(id = 2, belegNr = "2026-03-00x7"), Header(id = 3, bookId = 2, belegNr = "2026-03-00x7"))

        assertEquals("2026-03-00x7", strings("SELECT MAX(beleg_nr) FROM kassenbuch_header WHERE cash_book_id = 1").single(), "base read this")
        assertEquals("2026-03-0005", inTransaction { writer().nextBelegNr(1) })
        assertEquals("2026-03-0001", inTransaction { writer().nextBelegNr(2) })
    }

    @Test
    fun `lastBalanceInBook ignores the shop`() {
        // Book 3 belongs to shop 2, but an entry in it booked under shop 1 still continues its balance: the writer
        // chains by book alone, unlike currentBalance.
        insert(
            Header(id = 1, bookId = 3, shopId = 2, balance = "40.0000"),
            Header(id = 2, bookId = 3, shopId = 1, balance = "55.5000"),
            Header(id = 3, bookId = 1, balance = "-7.0000", createdAt = at(2026, 3, 1, 0, 0)),
            Header(id = 4, bookId = 1, balance = "12.0000", createdAt = at(2026, 3, 31, 0, 0)),
        )

        assertEquals("55.5000", inTransaction { repository.lastBalanceInBook(3) }.toPlainString())
        assertEquals("40.0000", inTransaction { repository.currentBalance(2, 3) }.toPlainString())
        assertEquals("12.0000", inTransaction { repository.lastBalanceInBook(1) }.toPlainString())
        assertEquals(BigDecimal.ZERO, inTransaction { repository.lastBalanceInBook(2) })
    }

    @Test
    fun `insertEntry writes header and lines at column scale with running sub_balance`() {
        val entry =
            NewKassenbuchEntry(
                shopId = 1,
                cashBookId = 2,
                counterpartyBookId = 1,
                transferId = "3f2a5c1e-0b7d-4e8a-9c6f-1d2e3f4a5b6c",
                employeeId = UUID.fromString(EMPLOYEE),
                entryType = KassenbuchEntryType.CASH_EXPENSE,
                belegNr = "2026-03-0042",
                belegDatum = "03.03.2026",
                belegtext = "Büromaterial",
                waehrung = "EUR",
                bu = "9",
                kost1 = "K1",
                kost2 = "K2",
                nachricht = "Quittung folgt",
                lateBookingReason = "Nachgetragen",
                correctsHeaderId = null,
                correctionRole = null,
                isZbonAggregate = false,
                tseSigningStatus = TseSigningStatus.NOT_APPLICABLE,
                lines =
                    listOf(
                        NewKassenbuchLine(BigDecimal("-11.9"), "19", "Papier", BigDecimal("2.5"), BigDecimal("0.5"), KassenbuchLineKind.STANDARD, null),
                        NewKassenbuchLine(BigDecimal("-4"), "7", null, null, null, KassenbuchLineKind.NON_CASH_PAYMENT, 4),
                        NewKassenbuchLine(BigDecimal("1.25"), null, "Rückgeld", null, null, KassenbuchLineKind.STANDARD, null),
                    ),
            )
        val createdAt = at(2026, 3, 3, 9, 15, 30, 120_500)

        val id = inTransaction { repository.insertEntry(entry, cashBookId = 2, openingBalance = BigDecimal("100"), createdAt = createdAt) }

        val header = checkNotNull(inTransaction { repository.findHeader(id) })
        val expected =
            KassenbuchHeaderRecord(
                id = id,
                shopId = 1,
                cashBookId = 2,
                counterpartyBookId = 1,
                transferId = "3f2a5c1e-0b7d-4e8a-9c6f-1d2e3f4a5b6c",
                employeeId = UUID.fromString(EMPLOYEE),
                entryType = KassenbuchEntryType.CASH_EXPENSE,
                belegNr = "2026-03-0042",
                belegDatum = "03.03.2026",
                belegtext = "Büromaterial",
                waehrung = "EUR",
                bu = "9",
                gegenkonto = null,
                kost1 = "K1",
                kost2 = "K2",
                nachricht = "Quittung folgt",
                lateBookingReason = "Nachgetragen",
                totalAmount = BigDecimal("-14.6500"),
                currentBalance = BigDecimal("85.3500"),
                tseTransactionId = null,
                zBonId = null,
                tseSigningStatus = TseSigningStatus.NOT_APPLICABLE,
                linkedDocumentId = null,
                correctsHeaderId = null,
                correctionRole = null,
                isLocked = false,
                isZbonAggregate = false,
                createdAt = createdAt,
            )
        assertEquals(expected, header)
        assertEquals(listOf("-14.6500", "85.3500"), listOf(header.totalAmount, header.currentBalance).map { it.toPlainString() })

        val lines = inTransaction { repository.linesOf(listOf(id)) }.getValue(id)
        assertEquals(listOf(0, 1, 2), lines.map { it.lineNumber })
        assertEquals(listOf("-11.90", "-4.00", "1.25"), lines.map { it.vorzBetrag.toPlainString() })
        assertEquals(listOf("88.1000", "84.1000", "85.3500"), lines.map { it.subBalance.toPlainString() })
        assertEquals(listOf("2.5000", null, null), lines.map { it.kostmenge?.toPlainString() })
        assertEquals(listOf("0.50", null, null), lines.map { it.skonto?.toPlainString() })
        assertEquals(listOf("19", "7", null), lines.map { it.ustSatz })
        assertEquals(listOf("Papier", null, "Rückgeld"), lines.map { it.belegtext })
        assertEquals(listOf(KassenbuchLineKind.STANDARD, KassenbuchLineKind.NON_CASH_PAYMENT, KassenbuchLineKind.STANDARD), lines.map { it.kind })
        assertEquals(listOf(null, 4L, null), lines.map { it.paymentTypeId })

        // A correction with no lines: total zero, the balance carries over, and the next id follows.
        val reversal =
            entry.copy(
                cashBookId = null,
                correctsHeaderId = id,
                correctionRole = CorrectionRole.REVERSAL,
                isZbonAggregate = true,
                tseSigningStatus = TseSigningStatus.PENDING,
                lines = emptyList(),
            )
        val second = inTransaction { repository.insertEntry(reversal, cashBookId = 1, openingBalance = BigDecimal("-3.5"), createdAt = createdAt) }
        val stored = checkNotNull(inTransaction { repository.findHeader(second) })
        assertTrue(second > id)
        assertEquals(listOf("0.0000", "-3.5000"), listOf(stored.totalAmount, stored.currentBalance).map { it.toPlainString() })
        assertEquals(1L, stored.cashBookId)
        assertEquals(id, stored.correctsHeaderId)
        assertEquals(CorrectionRole.REVERSAL, stored.correctionRole)
        assertTrue(stored.isZbonAggregate)
        assertEquals(TseSigningStatus.PENDING, stored.tseSigningStatus)
        assertTrue(inTransaction { repository.linesOf(listOf(second)) }.isEmpty())
    }

    @Test
    fun `lockUnlockedInBook locks only that book before the bound, plus the named header`() {
        insert(
            Header(id = 1, bookId = 2, createdAt = at(2026, 3, 3, 23, 59, 59, 999_999)),
            Header(id = 2, bookId = 2, createdAt = at(2026, 3, 4, 0, 0)),
            Header(id = 3, bookId = 2, createdAt = at(2026, 3, 5, 10, 0)),
            Header(id = 4, bookId = 2, createdAt = at(2026, 3, 1, 0, 0), isLocked = true),
            Header(id = 5, bookId = 1, createdAt = at(2026, 3, 1, 0, 0)),
            Header(id = 6, bookId = 2, createdAt = at(2026, 3, 6, 0, 0)),
        )
        val bound = at(2026, 3, 4, 0, 0)

        assertEquals(2, inTransaction { repository.lockUnlockedInBook(2, createdBefore = bound, alsoHeaderId = 3) })

        val locked = strings("SELECT id FROM kassenbuch_header WHERE is_locked = TRUE ORDER BY id").map { it?.toLong() }
        assertEquals(listOf(1L, 3L, 4L), locked)
        // Idempotent; without a header only the bound counts, and a header of another book is never locked.
        assertEquals(0, inTransaction { repository.lockUnlockedInBook(2, createdBefore = bound, alsoHeaderId = null) })
        assertEquals(0, inTransaction { repository.lockUnlockedInBook(2, createdBefore = bound, alsoHeaderId = 5) })
        assertEquals(2, inTransaction { repository.lockUnlockedInBook(2, createdBefore = at(2026, 3, 7, 0, 0), alsoHeaderId = null) })
        assertEquals(listOf(1L, 2L, 3L, 4L, 6L), strings("SELECT id FROM kassenbuch_header WHERE is_locked = TRUE ORDER BY id").map { it?.toLong() })
    }

    @Test
    fun `findByTransferId`() {
        insert(
            Header(id = 3, bookId = 2, transferId = "transfer-a", entryType = "CASH_TRANSFER_IN"),
            Header(id = 1, bookId = 1, transferId = "transfer-a", entryType = "CASH_TRANSFER_OUT"),
            Header(id = 2, bookId = 1, transferId = "transfer-b"),
        )

        assertEquals(listOf(1L, 3L), inTransaction { repository.findByTransferId("transfer-a") }.ids())
        assertEquals(KassenbuchEntryType.CASH_TRANSFER_OUT, inTransaction { repository.findByTransferId("transfer-a") }.first().entryType)
        assertEquals(emptyList(), inTransaction { repository.findByTransferId("transfer-none") })
    }

    @Test
    fun `idsOfZBon names only that closing's entries, id-ordered`() {
        execute(
            "INSERT INTO zbon (zbon_id, shop_info_id, employee_id, start_time, end_time, cancelled_amount, " +
                "total_pos_revenue, opening_balance, expenses, cash_revenue, closing_balance, created_at, zbon_nummer) VALUES " +
                "(2, 1, '$EMPLOYEE', ${at(2026, 3, 4, 8, 0).literal()}, ${at(2026, 3, 4, 22, 0).literal()}, '0.0000', " +
                "'0.0000', '0.0000', '0.0000', '0.0000', '0.0000', ${at(2026, 3, 4, 22, 0).literal()}, 2)",
        )
        insert(Header(id = 30, zBonId = 1), Header(id = 10, zBonId = 1, isZbonAggregate = true), Header(id = 20, zBonId = 2), Header(id = 15))
        // Rewrite the first row last, so a heap scan on Postgres does not return id order by accident.
        execute("UPDATE kassenbuch_header SET belegtext = 'Verkauf' WHERE id = 30")

        assertEquals(listOf(10L, 30L), inTransaction { repository.idsOfZBon(1) })
        assertEquals(listOf(20L), inTransaction { repository.idsOfZBon(2) })
        assertEquals(emptyList(), inTransaction { repository.idsOfZBon(99) })
        assertEquals(listOf(10L, 20L, 30L), inTransaction { repository.idsOfZBons(listOf(2, 1, 99)) }, "idsOfZBons: every closing, id order")
        assertEquals(emptyList(), inTransaction { repository.idsOfZBons(emptyList()) })
    }

    // --- the Z-Bon sweep ---

    @Test
    fun `unsweptInBooks takes the unlocked entries of the named books, id-ordered`() {
        insert(
            Header(id = 30, bookId = 1),
            Header(id = 10, bookId = 1),
            Header(id = 20, bookId = 1, isLocked = true),
            Header(id = 40, bookId = 2),
            Header(id = 50, bookId = 3, shopId = 2),
        )
        // Rewrite the lowest row last, so a heap scan on Postgres does not return id order by accident.
        execute("UPDATE kassenbuch_header SET belegtext = 'Verkauf' WHERE id = 10")

        assertEquals(listOf(10L, 30L, 50L), inTransaction { repository.unsweptInBooks(listOf(1L, 3L)) }.ids())
        assertEquals(listOf(40L), inTransaction { repository.unsweptInBooks(listOf(2L)) }.ids())
        assertEquals(
            listOf(10L, 30L, 50L),
            inTransaction { repository.unsweptInBooks(listOf(3L) + (1000L until 1600L) + listOf(1L)) }.ids(),
            "chunked and merged in id order",
        )
        assertEquals(emptyList(), inTransaction { repository.unsweptInBooks(emptyList()) })
        val record = inTransaction { repository.unsweptInBooks(listOf(1L)) }.first()
        assertEquals(BigDecimal("10.0000"), record.totalAmount)
        assertEquals(KassenbuchEntryType.CASH_SALE, record.entryType)
    }

    @Test
    fun `sweepIntoZBon locks the named entries and keeps an existing zbon_id`() {
        execute(
            "INSERT INTO zbon (zbon_id, shop_info_id, employee_id, start_time, end_time, cancelled_amount, " +
                "total_pos_revenue, opening_balance, expenses, cash_revenue, closing_balance, created_at, zbon_nummer) VALUES " +
                "(2, 1, '$EMPLOYEE', ${at(2026, 3, 4, 8, 0).literal()}, ${at(2026, 3, 4, 22, 0).literal()}, '0.0000', " +
                "'0.0000', '0.0000', '0.0000', '0.0000', '0.0000', ${at(2026, 3, 4, 22, 0).literal()}, 2)",
        )
        insert(Header(id = 1), Header(id = 2, zBonId = 1), Header(id = 3), Header(id = 4))

        assertEquals(3, inTransaction { repository.sweepIntoZBon(listOf(1L, 2L, 3L, 3L), 2) }, "repeated ids count once")

        assertEquals(listOf("1", "2", "3"), strings("SELECT id FROM kassenbuch_header WHERE is_locked = TRUE ORDER BY id"))
        assertEquals(listOf("2"), strings("SELECT zbon_id FROM kassenbuch_header WHERE id IN (1, 3) GROUP BY zbon_id"))
        assertEquals(listOf("1"), strings("SELECT zbon_id FROM kassenbuch_header WHERE id = 2"), "an existing zbon_id is kept")
        assertEquals(listOf(null), strings("SELECT zbon_id FROM kassenbuch_header WHERE id = 4"), "an unnamed entry is untouched")
        assertEquals(0, inTransaction { repository.sweepIntoZBon(emptyList(), 2) })
        assertEquals(1, inTransaction { repository.sweepIntoZBon((1000L until 1600L) + listOf(4L), 2) }, "chunked")
        assertEquals(listOf("2"), strings("SELECT zbon_id FROM kassenbuch_header WHERE id = 4"))
    }

    @Test
    fun `countUnlockedInBooks counts the unlocked entries of the named books only`() {
        insert(
            Header(id = 1, bookId = 1),
            Header(id = 2, bookId = 1),
            Header(id = 3, bookId = 1, isLocked = true),
            Header(id = 4, bookId = 2),
            Header(id = 5, bookId = 3, shopId = 2),
        )

        assertEquals(3, inTransaction { repository.countUnlockedInBooks(listOf(1L, 3L)) })
        assertEquals(1, inTransaction { repository.countUnlockedInBooks(listOf(2L)) })
        assertEquals(3, inTransaction { repository.countUnlockedInBooks(listOf(1L) + (1000L until 1600L) + listOf(3L)) }, "chunked")
        assertEquals(0, inTransaction { repository.countUnlockedInBooks(emptyList()) })
        assertEquals(0, inTransaction { repository.countUnlockedInBooks(listOf(777L)) })
    }

    // --- the DSFinV-K export ---

    @Test
    fun `exportCandidates admits by zbon_id or window, inclusive, no duplicates, id order, past 500 ids`() {
        execute(
            "INSERT INTO zbon (zbon_id, shop_info_id, employee_id, start_time, end_time, cancelled_amount, " +
                "total_pos_revenue, opening_balance, expenses, cash_revenue, closing_balance, created_at, zbon_nummer) VALUES " +
                "(2, 1, '$EMPLOYEE', ${at(2026, 3, 4, 8, 0).literal()}, ${at(2026, 3, 4, 22, 0).literal()}, '0.0000', " +
                "'0.0000', '0.0000', '0.0000', '0.0000', '0.0000', ${at(2026, 3, 4, 22, 0).literal()}, 2)",
        )
        val start = at(2026, 3, 3, 8, 0)
        val end = at(2026, 3, 3, 22, 0)
        insert(
            Header(id = 60, zBonId = 1, createdAt = at(2026, 3, 3, 12, 0)),
            Header(id = 30, zBonId = 1, createdAt = at(2026, 1, 1, 0, 0)),
            Header(id = 20, createdAt = end),
            Header(id = 50, zBonId = 2, createdAt = at(2026, 3, 3, 15, 0), bookId = 3, shopId = 2),
            Header(id = 40, createdAt = at(2026, 3, 3, 22, 0, 0, 1)),
            Header(id = 5, createdAt = at(2026, 3, 3, 7, 59, 59, 999_999)),
            Header(id = 70, zBonId = 2, createdAt = at(2026, 3, 4, 12, 0)),
            Header(id = 10, createdAt = start),
        )
        // Rewrite the lowest admitted row last, so a heap scan on Postgres does not return id order by accident.
        execute("UPDATE kassenbuch_header SET belegtext = 'Verkauf' WHERE id = 10")

        assertEquals(
            listOf(10L, 20L, 30L, 50L, 60L),
            inTransaction { repository.exportCandidates(listOf(1L), start, end) }.ids(),
            "30 by its zbon_id although created outside, 10 and 20 on the bounds, 50 by the window although it names " +
                "closing 2, 60 by both but once; 5 and 40 one microsecond outside, 70 by neither",
        )
        assertEquals(
            listOf(10L, 20L, 30L, 50L, 60L, 70L),
            inTransaction { repository.exportCandidates(listOf(2L) + (1000L until 1600L) + listOf(1L), start, end) }.ids(),
            "chunked and merged in id order",
        )
        assertEquals(
            listOf(10L, 20L, 50L, 60L),
            inTransaction { repository.exportCandidates(emptyList(), start, end) }.ids(),
            "no closing: the window alone",
        )
        assertEquals(
            listOf(30L, 60L),
            inTransaction { repository.exportCandidates(listOf(1L), at(2026, 5, 1, 0, 0), at(2026, 5, 2, 0, 0)) }.ids(),
        )
        val record = inTransaction { repository.exportCandidates(listOf(1L), start, end) }.single { it.id == 30L }
        assertEquals(inTransaction { repository.findHeader(30) }, record, "the full record")
    }

    @Test
    fun `headerExists`() {
        insert(Header(id = 5))

        assertTrue(inTransaction { repository.headerExists(5) })
        assertFalse(inTransaction { repository.headerExists(6) })
    }

    @Test
    fun `clearLinkedDocument`() {
        insert(Header(id = 1, linkedDocumentId = 600), Header(id = 2, linkedDocumentId = 601), Header(id = 3))

        assertTrue(inTransaction { repository.clearLinkedDocument(1) })
        assertTrue(inTransaction { repository.clearLinkedDocument(3) }, "an entry without a link is cleared all the same")
        assertFalse(inTransaction { repository.clearLinkedDocument(99) })

        assertNull(linkedDocumentOf(1))
        assertEquals(601L, linkedDocumentOf(2))
        assertNull(linkedDocumentOf(3))
    }

    @Test
    fun `headerLinkedTo`() {
        insert(Header(id = 1, linkedDocumentId = 600), Header(id = 2, linkedDocumentId = 601), Header(id = 3))

        assertEquals(2L, inTransaction { repository.headerLinkedTo(601) })
        assertEquals(1L, inTransaction { repository.headerLinkedTo(600) })
        assertNull(inTransaction { repository.headerLinkedTo(602) })
    }

    private companion object {
        const val EMPLOYEE = "6f1c2b9e-3a4d-4e5f-8a7b-9c0d1e2f3a4b"
        val T0 = at(2026, 3, 3, 12, 0)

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
