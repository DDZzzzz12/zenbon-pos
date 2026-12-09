package org.example.project.features.kassenbuch

import kotlinx.coroutines.runBlocking
import kotlinx.datetime.LocalDateTime
import org.example.project.db.DatabaseEngine
import org.example.project.db.adapters.LocalDateTimeTextAdapter
import org.example.project.features.kassenbuch.data.repository.ZBonCloseReaderImpl
import org.example.project.features.kassenbuch.domain.models.ZBonCloseFacts
import org.example.project.features.kassenbuch.domain.repository.ZBonCloseReader
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import java.math.BigDecimal
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Behaviour [ZBonCloseReaderImpl] must show on every engine. Subclasses supply a fresh, empty database with the fiscal
 * schema per test through [newEngine]. Z-Bons are inserted with raw SQL so that the highest number of shop 1 (Z-Bon 10,
 * number 3) is neither its first-inserted, its highest-id nor its latest-ending row, and shop 2 holds a higher number (9) than any of
 * shop 1. Shop 3 has no Z-Bon.
 */
abstract class ZBonCloseReaderContract {
    abstract fun newEngine(): DatabaseEngine

    /** Cleanup that must run once the engine is closed (deleting a database file). */
    protected open fun afterEngineClosed() = Unit

    protected open fun newReader(engine: DatabaseEngine): ZBonCloseReader = ZBonCloseReaderImpl(engine)

    private lateinit var engine: DatabaseEngine
    private lateinit var reader: ZBonCloseReader

    @BeforeEach
    fun setUpContract() {
        engine = newEngine()
        reader = newReader(engine)
        (1L..3L).forEach { execute("INSERT INTO shop_info (shop_id) VALUES ($it)") }
        execute("INSERT INTO employees (employee_id) VALUES ('$EMPLOYEE')")
        zBon(id = 30, shopId = 1, nummer = 2, end = at(2026, 3, 5, 22, 0), closing = "150.0000")
        zBon(id = 10, shopId = 1, nummer = 3, end = at(2026, 3, 3, 22, 0, 5, 123_456), closing = "385.05")
        zBon(id = 20, shopId = 1, nummer = 1, end = at(2026, 3, 1, 22, 0), closing = "-7.5")
        zBon(id = 40, shopId = 2, nummer = 9, end = at(2026, 3, 9, 22, 0), closing = "999.0000")
    }

    @AfterEach
    fun closeEngine() {
        engine.close()
        afterEngineClosed()
    }

    private fun <T> inTransaction(block: () -> T): T = runBlocking { engine.transactor.run(write = true, block = block) }

    private fun execute(sql: String) = inTransaction { engine.driver.execute(null, sql, 0) }

    private fun LocalDateTime.literal(): String = "'${LocalDateTimeTextAdapter.encode(this)}'"

    /** A `zbon` row; [closing] is written as given, so a value below the column scale is possible. */
    private fun zBon(
        id: Long,
        shopId: Long,
        nummer: Long,
        end: LocalDateTime,
        closing: String,
    ) = execute(
        "INSERT INTO zbon (zbon_id, shop_info_id, employee_id, start_time, end_time, cancelled_amount, total_pos_revenue, " +
            "opening_balance, expenses, cash_revenue, closing_balance, created_at, zbon_nummer) VALUES ($id, $shopId, " +
            "'$EMPLOYEE', ${at(2026, 3, 1, 6, 0).literal()}, ${end.literal()}, '0.0000', '0.0000', '0.0000', '0.0000', " +
            "'0.0000', '$closing', ${end.literal()}, $nummer)",
    )

    @Test
    fun `latestOfShop is the highest zbon_nummer of that shop only`() {
        val expected = ZBonCloseFacts(zBonId = 10, zbonNummer = 3, endTime = at(2026, 3, 3, 22, 0, 5, 123_456), closingBalance = BigDecimal("385.0500"))
        val latest = inTransaction { reader.latestOfShop(1) }
        assertEquals(expected, latest)
        assertEquals("385.0500", latest?.closingBalance?.toPlainString())
        assertEquals(40L, inTransaction { reader.latestOfShop(2) }?.zBonId)
    }

    @Test
    fun `no zbon reads as null`() {
        assertNull(inTransaction { reader.latestOfShop(3) })
        assertNull(inTransaction { reader.latestOfShop(99) })
    }

    @Test
    fun `numbersOf skips unknown ids`() {
        assertEquals(mapOf(10L to 3L, 20L to 1L, 40L to 9L), inTransaction { reader.numbersOf(listOf(40L, 999L, 20L, 10L, 10L)) })
        assertEquals(emptyMap(), inTransaction { reader.numbersOf(emptyList()) })
    }

    @Test
    fun `numbersOf reads over 500 ids`() {
        val ids = (1000L..1500L).toList() + listOf(30L, 20L)
        assertEquals(mapOf(30L to 2L, 20L to 1L), inTransaction { reader.numbersOf(ids) })
    }

    @Test
    fun `anyClosingExists spans shops`() {
        assertTrue(inTransaction { reader.anyClosingExists() })
        execute("DELETE FROM zbon WHERE shop_info_id = 1")
        assertTrue(inTransaction { reader.anyClosingExists() }, "shop 2's Z-Bon is a closing too")
        execute("DELETE FROM zbon")
        assertFalse(inTransaction { reader.anyClosingExists() })
    }

    private companion object {
        const val EMPLOYEE = "6f1c2b9e-3a4d-4e5f-8a7b-9c0d1e2f3a4b"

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
