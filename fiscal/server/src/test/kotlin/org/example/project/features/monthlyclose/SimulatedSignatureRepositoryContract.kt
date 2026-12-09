package org.example.project.features.monthlyclose

import kotlinx.coroutines.runBlocking
import kotlinx.datetime.LocalDateTime
import org.example.project.db.DatabaseEngine
import org.example.project.db.adapters.LocalDateTimeTextAdapter
import org.example.project.features.monthlyclose.data.repository.SimulatedSignatureRepositoryImpl
import org.example.project.features.monthlyclose.domain.repository.SimulatedSignatureRepository
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals

/**
 * Behaviour [SimulatedSignatureRepositoryImpl] must show on every engine. Subclasses supply a fresh, empty database with
 * the fiscal schema per test through [newEngine]. Rows are inserted with raw SQL into `tse_transaction`,
 * `kassenbuch_header` and the `bill`, `t_order` and `cancellation` stubs.
 *
 * TSE transactions of the fixture:
 *
 * | id | tse_serial_number          | tse_serial_hex            | simulated? |
 * |----|----------------------------|---------------------------|------------|
 * | 1  | `U0lNLVRTRS0wMDE=` (Base64)| null                      | yes        |
 * | 2  | `cmVhbC1zZXJpYWw=` (real)  | `53494D2D5453452D303031`  | yes (hex column) |
 * | 3  | `SIM-TSE-001` (plain)      | null                      | yes        |
 * | 4  | `cmVhbC1zZXJpYWw=` (real)  | `7265616C2D73657269616C`  | no         |
 * | 5  | `53494D2D5453452D303031`   | null                      | yes (pre-V82 hex in the number column) |
 */
abstract class SimulatedSignatureRepositoryContract {
    abstract fun newEngine(): DatabaseEngine

    /** Cleanup that must run once the engine is closed (deleting a database file). */
    protected open fun afterEngineClosed() = Unit

    protected open fun newRepository(engine: DatabaseEngine): SimulatedSignatureRepository = SimulatedSignatureRepositoryImpl(engine)

    private lateinit var engine: DatabaseEngine
    private lateinit var repository: SimulatedSignatureRepository
    private var nextId = 100L

    @BeforeEach
    fun setUpContract() {
        engine = newEngine()
        repository = newRepository(engine)
        execute("INSERT INTO shop_info (shop_id) VALUES (1)")
        execute("INSERT INTO employees (employee_id) VALUES ('$EMPLOYEE')")
        execute(
            "INSERT INTO cash_book (id, shop_id, \"name\", is_fiscal, datev_account, created_at) " +
                "VALUES (1, 1, 'Ladenkasse', TRUE, '1000', ${START.literal()})",
        )
        tse(1, number = "U0lNLVRTRS0wMDE=", hex = null)
        tse(2, number = REAL_BASE64, hex = "53494D2D5453452D303031")
        tse(3, number = "SIM-TSE-001", hex = null)
        tse(4, number = REAL_BASE64, hex = "7265616C2D73657269616C")
        tse(5, number = "53494D2D5453452D303031", hex = null)
    }

    @AfterEach
    fun closeEngine() {
        engine.close()
        afterEngineClosed()
    }

    @Test
    fun `each kind counts only SIGNED rows in the window with a simulated serial`() {
        assertEquals(0, count())
        Kind.entries.forEachIndexed { index, kind ->
            row(kind, at = IN_WINDOW, tx = 1, status = "SIGNED")
            row(kind, at = IN_WINDOW, tx = 1, status = "SIMULATION")
            row(kind, at = IN_WINDOW, tx = 1, status = "PENDING")
            row(kind, at = IN_WINDOW, tx = 4, status = "SIGNED")
            row(kind, at = IN_WINDOW, tx = null, status = "SIGNED")
            row(kind, at = BEFORE, tx = 1, status = "SIGNED")
            row(kind, at = END, tx = 1, status = "SIGNED")
            assertEquals(index + 1, count(), "after seeding ${kind.name}: one more counted row")
        }
    }

    @Test
    fun `hex and base64 serials both match`() {
        listOf(1L, 2L, 3L, 5L, 4L).forEach { tx -> row(Kind.BILL, at = IN_WINDOW, tx = tx, status = "SIGNED") }
        assertEquals(4, count(), "Base64, hex in tse_serial_hex, plain and hex in tse_serial_number; the real serial is not")
        listOf(2L, 5L).forEach { tx -> row(Kind.ORDER, at = IN_WINDOW, tx = tx, status = "SIGNED") }
        assertEquals(6, count())
    }

    @Test
    fun `the window is half-open`() {
        Kind.entries.forEach { kind ->
            row(kind, at = START, tx = 1, status = "SIGNED")
            row(kind, at = LAST_MICROSECOND, tx = 1, status = "SIGNED")
            row(kind, at = END, tx = 1, status = "SIGNED")
            row(kind, at = BEFORE, tx = 1, status = "SIGNED")
        }
        assertEquals(8, count(), "the start and the last microsecond are in, the end and before the start are out")
        assertEquals(0, inTransaction { repository.countSimulatedButSigned(END, END) }, "an empty window")
    }

    private enum class Kind { BILL, KASSENBUCH, ORDER, CANCELLATION }

    private fun count(): Int = inTransaction { repository.countSimulatedButSigned(START, END) }

    private fun <T> inTransaction(block: () -> T): T = runBlocking { engine.transactor.run(write = true, block = block) }

    private fun execute(sql: String) = inTransaction { engine.driver.execute(null, sql, 0) }

    private fun LocalDateTime.literal(): String = "'${LocalDateTimeTextAdapter.encode(this)}'"

    private fun String?.literal(): String = this?.let { "'$it'" } ?: "NULL"

    private fun tse(
        id: Long,
        number: String,
        hex: String?,
    ) = execute(
        "INSERT INTO tse_transaction (id, tse_serial_number, transaction_number, tse_serial_hex) " +
            "VALUES ($id, '$number', $id, ${hex.literal()})",
    )

    private fun row(
        kind: Kind,
        at: LocalDateTime,
        tx: Long?,
        status: String,
    ) {
        val id = nextId++
        val txLiteral = tx?.toString() ?: "NULL"
        when (kind) {
            Kind.BILL ->
                execute("INSERT INTO bill (id, end_time, tse_transaction_id, tse_signing_status) VALUES ($id, ${at.literal()}, $txLiteral, '$status')")
            Kind.ORDER ->
                execute("INSERT INTO t_order (id, order_time, tse_transaction_id, tse_signing_status) VALUES ($id, ${at.literal()}, $txLiteral, '$status')")
            Kind.CANCELLATION ->
                execute(
                    "INSERT INTO cancellation (id, created_at, tse_transaction_id, tse_signing_status) VALUES ($id, ${at.literal()}, $txLiteral, '$status')",
                )
            Kind.KASSENBUCH ->
                execute(
                    "INSERT INTO kassenbuch_header (id, shop_id, cash_book_id, employee_id, entry_type, beleg_nr, beleg_datum, belegtext, " +
                        "total_amount, current_balance, tse_transaction_id, tse_signing_status, created_at) VALUES (" +
                        "$id, 1, 1, '$EMPLOYEE', 'CASH_SALE', '2026-03-$id', '10.03.2026', 'Verkauf', '10.0000', '10.0000', " +
                        "$txLiteral, '$status', ${at.literal()})",
                )
        }
    }

    private companion object {
        const val EMPLOYEE = "00000000-0000-0000-0000-0000000005a1"
        const val REAL_BASE64 = "cmVhbC1zZXJpYWw="
        val START = LocalDateTime(2026, 3, 1, 0, 0, 0)
        val END = LocalDateTime(2026, 4, 1, 0, 0, 0)
        val IN_WINDOW = LocalDateTime(2026, 3, 18, 12, 0, 0)
        val BEFORE = LocalDateTime(2026, 2, 28, 23, 59, 59)
        val LAST_MICROSECOND = LocalDateTime(2026, 3, 31, 23, 59, 59, 999_999_000)
    }
}
