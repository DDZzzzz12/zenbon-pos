package org.example.project.features.zBon

import kotlinx.coroutines.runBlocking
import kotlinx.datetime.LocalDateTime
import org.example.project.core.domain.enums.zBon.TipPayoutMethod
import org.example.project.db.DatabaseEngine
import org.example.project.db.adapters.LocalDateTimeTextAdapter
import org.example.project.features.zBon.data.repository.EmployeeTipPayoutRepositoryImpl
import org.example.project.features.zBon.domain.models.EmployeeTipPayoutRecord
import org.example.project.features.zBon.domain.models.NewEmployeeTipPayout
import org.example.project.features.zBon.domain.repository.EmployeeTipPayoutRepository
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import java.math.BigDecimal
import java.util.UUID
import kotlin.test.assertEquals
import kotlin.test.assertFails
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Behaviour [EmployeeTipPayoutRepositoryImpl] must show on every engine. Subclasses supply a fresh, empty database
 * with the fiscal schema per test through [newEngine].
 *
 * Fixture (raw SQL, ids out of insertion order; [SECOND] sorts before [FIRST], so the (zbon_id, employee_id) index
 * order differs from id order too). Closing 1:
 * - 4: [FIRST], cash, entry 10, reversed by 3 (entry 13);
 * - 2: [SECOND], cash, entry 11, never reversed;
 * - 5: [SECOND], bank/payroll settlement, reversed by 6;
 * - 8: [FIRST], bank/payroll settlement, never reversed.
 *
 * Closing 2: 7, [FIRST], cash, entry 12.
 */
abstract class EmployeeTipPayoutRepositoryContract {
    abstract fun newEngine(): DatabaseEngine

    /** Cleanup that must run once the engine is closed (deleting a database file). */
    protected open fun afterEngineClosed() = Unit

    protected open fun newRepository(engine: DatabaseEngine): EmployeeTipPayoutRepository = EmployeeTipPayoutRepositoryImpl(engine)

    private lateinit var engine: DatabaseEngine
    private lateinit var repository: EmployeeTipPayoutRepository

    @BeforeEach
    fun setUpContract() {
        engine = newEngine()
        repository = newRepository(engine)
        execute("INSERT INTO shop_info (shop_id) VALUES (1)")
        listOf(FIRST, SECOND, OPERATOR).forEach { execute("INSERT INTO employees (employee_id) VALUES ('$it')") }
        execute(
            "INSERT INTO cash_book (id, shop_id, \"name\", is_fiscal, datev_account, created_at) " +
                "VALUES (1, 1, 'Ladenkasse', TRUE, '1000', ${at(2026, 1, 1, 0, 0).literal()})",
        )
        (10L..14L).forEach { header(it) }
        zBon(1, nummer = 1)
        zBon(2, nummer = 2)
        payout(4, zBonId = 1, employee = FIRST, headerId = 10, amount = "12.5000", createdAt = at(2026, 4, 30, 20, 0, 1, 250_001))
        payout(2, zBonId = 1, employee = SECOND, headerId = 11, amount = "7.0000")
        payout(7, zBonId = 2, employee = FIRST, headerId = 12, amount = "3.0000")
        payout(3, zBonId = 1, employee = FIRST, headerId = 13, amount = "12.5000", reverses = 4)
        payout(5, zBonId = 1, employee = SECOND, headerId = null, method = "BANK_PAYROLL", amount = "20.0000")
        payout(6, zBonId = 1, employee = SECOND, headerId = null, method = "BANK_PAYROLL", amount = "20.0000", reverses = 5)
        payout(8, zBonId = 1, employee = FIRST, headerId = null, method = "BANK_PAYROLL", amount = "1.2500")
    }

    @AfterEach
    fun closeEngine() {
        engine.close()
        afterEngineClosed()
    }

    private fun <T> inTransaction(block: () -> T): T = runBlocking { engine.transactor.run(write = true, block = block) }

    private fun execute(sql: String) = inTransaction { engine.driver.execute(null, sql, 0) }

    private fun Long?.literal(): String = this?.toString() ?: "NULL"

    private fun LocalDateTime.literal(): String = "'${LocalDateTimeTextAdapter.encode(this)}'"

    private fun header(id: Long) =
        execute(
            "INSERT INTO kassenbuch_header (id, shop_id, cash_book_id, employee_id, entry_type, beleg_nr, beleg_datum, " +
                "belegtext, waehrung, total_amount, current_balance, tse_signing_status, is_locked, is_zbon_aggregate, " +
                "created_at) VALUES ($id, 1, 1, '$OPERATOR', 'WITHDRAWAL', '2026-04-00$id', '30.04.2026', 'Trinkgeld', " +
                "'EUR', '-1.0000', '100.0000', 'SIGNED', FALSE, FALSE, ${at(2026, 4, 30, 18, 0).literal()})",
        )

    private fun zBon(
        id: Long,
        nummer: Long,
    ) = execute(
        "INSERT INTO zbon (zbon_id, shop_info_id, employee_id, start_time, end_time, cancelled_amount, total_pos_revenue, " +
            "opening_balance, expenses, cash_revenue, closing_balance, created_at, zbon_nummer) VALUES ($id, 1, " +
            "'$OPERATOR', ${at(2026, 4, 30, 6, 0).literal()}, ${at(2026, 4, 30, 22, 0).literal()}, '0.0000', '0.0000', " +
            "'0.0000', '0.0000', '0.0000', '0.0000', ${at(2026, 4, 30, 22, 0).literal()}, $nummer)",
    )

    @Suppress("LongParameterList")
    private fun payout(
        id: Long,
        zBonId: Long,
        employee: String,
        headerId: Long?,
        amount: String,
        method: String = "CASH",
        reverses: Long? = null,
        createdAt: LocalDateTime = at(2026, 4, 30, 20, 0),
    ) = execute(
        "INSERT INTO employee_tip_payout (id, zbon_id, employee_id, kassenbuch_header_id, \"method\", amount, " +
            "created_by_employee_id, created_at, reverses_payout_id) VALUES ($id, $zBonId, '$employee', ${headerId.literal()}, " +
            "'$method', '$amount', '$OPERATOR', ${createdAt.literal()}, ${reverses.literal()})",
    )

    @Test
    fun `insert stores the given method and every column`() {
        // The fixture's rows carry explicit ids, which a PostgreSQL sequence does not skip: start empty. The
        // reversal rows go first: SQLite checks the self-reference row by row.
        execute("DELETE FROM employee_tip_payout WHERE reverses_payout_id IS NOT NULL")
        execute("DELETE FROM employee_tip_payout")
        val createdAt = at(2026, 5, 1, 9, 30, 5, 123_456)
        val cash =
            NewEmployeeTipPayout(
                zBonId = 2,
                employeeId = UUID.fromString(FIRST),
                kassenbuchHeaderId = 10,
                method = TipPayoutMethod.CASH,
                amount = BigDecimal("12.5"),
                createdBy = UUID.fromString(OPERATOR),
                createdAt = createdAt,
                reversesPayoutId = null,
            )
        val cashId = inTransaction { repository.insert(cash) }
        // A reversal row that names its method explicitly (the column default is CASH).
        val reversal =
            cash.copy(
                employeeId = UUID.fromString(SECOND),
                kassenbuchHeaderId = null,
                method = TipPayoutMethod.BANK_PAYROLL,
                amount = BigDecimal("0.07"),
                reversesPayoutId = cashId,
            )
        val reversalId = inTransaction { repository.insert(reversal) }

        val expected =
            listOf(
                EmployeeTipPayoutRecord(
                    id = cashId,
                    zBonId = 2,
                    employeeId = UUID.fromString(FIRST),
                    kassenbuchHeaderId = 10,
                    method = TipPayoutMethod.CASH,
                    amount = BigDecimal("12.5000"),
                    createdByEmployeeId = UUID.fromString(OPERATOR),
                    createdAt = createdAt,
                    reversesPayoutId = null,
                ),
                EmployeeTipPayoutRecord(
                    id = reversalId,
                    zBonId = 2,
                    employeeId = UUID.fromString(SECOND),
                    kassenbuchHeaderId = null,
                    method = TipPayoutMethod.BANK_PAYROLL,
                    amount = BigDecimal("0.0700"),
                    createdByEmployeeId = UUID.fromString(OPERATOR),
                    createdAt = createdAt,
                    reversesPayoutId = cashId,
                ),
            )
        val stored = inTransaction { repository.ofClosing(2) }
        assertEquals(expected, stored)
        assertEquals(listOf("12.5000", "0.0700"), stored.map { it.amount.toPlainString() })
        assertEquals(expected[1], inTransaction { repository.reversalOf(cashId) })
    }

    @Test
    fun `ofClosing is id-ordered and scoped to the closing`() {
        assertEquals(listOf(2L, 3L, 4L, 5L, 6L, 8L), inTransaction { repository.ofClosing(1) }.map { it.id })
        assertEquals(listOf(7L), inTransaction { repository.ofClosing(2) }.map { it.id })
        assertEquals(emptyList(), inTransaction { repository.ofClosing(99) })
    }

    @Test
    fun `every column of a fixture row reads back as stored, the amount at scale 4`() {
        val expected =
            EmployeeTipPayoutRecord(
                id = 4,
                zBonId = 1,
                employeeId = UUID.fromString(FIRST),
                kassenbuchHeaderId = 10,
                method = TipPayoutMethod.CASH,
                amount = BigDecimal("12.5000"),
                createdByEmployeeId = UUID.fromString(OPERATOR),
                createdAt = at(2026, 4, 30, 20, 0, 1, 250_001),
                reversesPayoutId = null,
            )
        assertEquals(expected, inTransaction { repository.ofClosing(1) }.single { it.id == 4L })
        assertEquals("1.2500", inTransaction { repository.ofClosing(1) }.single { it.id == 8L }.amount.toPlainString())
    }

    @Test
    fun `idOfHeader finds the payout or reversal row of an entry`() {
        assertEquals(4L, inTransaction { repository.idOfHeader(10) })
        assertEquals(3L, inTransaction { repository.idOfHeader(13) })
        assertEquals(7L, inTransaction { repository.idOfHeader(12) })
        assertNull(inTransaction { repository.idOfHeader(14) })
    }

    /**
     * "Open" means "not itself a reversal row", exactly as the base guard reads it: a reversed payout is still found,
     * so the caller can refuse it as ALREADY_REVERSED rather than NOT_A_PAYOUT.
     */
    @Test
    fun `openCashPayout ignores reversal rows and other closings, and still finds a reversed payout`() {
        assertEquals(4L, inTransaction { repository.openCashPayout(zBonId = 1, headerId = 10) }?.id)
        assertEquals(2L, inTransaction { repository.openCashPayout(zBonId = 1, headerId = 11) }?.id)
        assertNull(inTransaction { repository.openCashPayout(zBonId = 1, headerId = 13) })
        assertNull(inTransaction { repository.openCashPayout(zBonId = 2, headerId = 10) })
        assertEquals(7L, inTransaction { repository.openCashPayout(zBonId = 2, headerId = 12) }?.id)
        assertNull(inTransaction { repository.openCashPayout(zBonId = 1, headerId = 14) })
    }

    @Test
    fun `openSettlement only BANK_PAYROLL and never a reversal row`() {
        assertEquals(8L, inTransaction { repository.openSettlement(zBonId = 1, payoutId = 8) }?.id)
        // Reversed, but not itself a reversal row: found, the caller refuses it as already reversed.
        assertEquals(5L, inTransaction { repository.openSettlement(zBonId = 1, payoutId = 5) }?.id)
        assertNull(inTransaction { repository.openSettlement(zBonId = 1, payoutId = 6) })
        assertNull(inTransaction { repository.openSettlement(zBonId = 1, payoutId = 4) })
        assertNull(inTransaction { repository.openSettlement(zBonId = 2, payoutId = 8) })
        assertNull(inTransaction { repository.openSettlement(zBonId = 1, payoutId = 99) })
    }

    @Test
    fun `reversalOf finds the row reversing a payout`() {
        assertEquals(3L, inTransaction { repository.reversalOf(4) }?.id)
        assertEquals(6L, inTransaction { repository.reversalOf(5) }?.id)
        assertNull(inTransaction { repository.reversalOf(2) })
        assertNull(inTransaction { repository.reversalOf(8) })
        assertNull(inTransaction { repository.reversalOf(3) })
    }

    @Test
    fun `the unique kassenbuch_header_id and reverses_payout_id refuse a second row`() {
        assertUniqueViolation(HEADER_UNIQUE, "kassenbuch_header_id") {
            payout(20, zBonId = 2, employee = SECOND, headerId = 10, amount = "1.0000")
        }
        assertUniqueViolation(REVERSES_UNIQUE, "reverses_payout_id") {
            payout(21, zBonId = 1, employee = FIRST, headerId = 14, amount = "12.5000", reverses = 4)
        }
        assertUniqueViolation(REVERSES_UNIQUE, "reverses_payout_id") {
            payout(22, zBonId = 1, employee = SECOND, headerId = null, method = "BANK_PAYROLL", amount = "20.0000", reverses = 5)
        }
        assertEquals(listOf(2L, 3L, 4L, 5L, 6L, 8L), inTransaction { repository.ofClosing(1) }.map { it.id })
        assertEquals(listOf(7L), inTransaction { repository.ofClosing(2) }.map { it.id })
    }

    /**
     * [block] fails on the unique index [index] over [column], not on any other constraint: Postgres names the
     * constraint (`duplicate key value violates unique constraint "<index>"`), SQLite names the column
     * (`UNIQUE constraint failed: employee_tip_payout.<column>`). The messages of the whole cause chain are searched.
     */
    private fun assertUniqueViolation(
        index: String,
        column: String,
        block: () -> Unit,
    ) {
        val failure = assertFails(block)
        val messages = generateSequence(failure) { it.cause }.mapNotNull { it.message }.joinToString(" | ")
        assertTrue(
            index in messages || ("UNIQUE" in messages && "employee_tip_payout.$column" in messages),
            "expected the unique index $index to refuse the row, got: $messages",
        )
    }

    private companion object {
        const val HEADER_UNIQUE = "employee_tip_payout_kassenbuch_header_id_unique"
        const val REVERSES_UNIQUE = "employee_tip_payout_reverses_payout_id_unique"
        const val FIRST = "e1a2b3c4-0000-4000-8000-000000000001"
        const val SECOND = "0b1c2d3e-0000-4000-8000-000000000002"
        const val OPERATOR = "6f1c2b9e-3a4d-4e5f-8a7b-9c0d1e2f3a4b"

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
