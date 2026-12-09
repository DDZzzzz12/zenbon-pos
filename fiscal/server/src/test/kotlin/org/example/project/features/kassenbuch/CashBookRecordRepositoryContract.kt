package org.example.project.features.kassenbuch

import app.cash.sqldelight.db.QueryResult
import kotlinx.coroutines.runBlocking
import kotlinx.datetime.LocalDateTime
import org.example.project.core.domain.enums.kassenbuch.CashBookCloseInterval
import org.example.project.db.DatabaseEngine
import org.example.project.db.adapters.LocalDateTimeTextAdapter
import org.example.project.features.kassenbuch.data.repository.CashBookRecordRepositoryImpl
import org.example.project.features.kassenbuch.domain.models.CashBookChange
import org.example.project.features.kassenbuch.domain.models.CashBookRecord
import org.example.project.features.kassenbuch.domain.models.NewCashBook
import org.example.project.features.kassenbuch.domain.repository.CashBookRecordRepository
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Behaviour [CashBookRecordRepositoryImpl] must show on every engine. Subclasses supply a fresh, empty database with the
 * fiscal schema per test through [newEngine]. Fixture rows are inserted with raw SQL, in descending id order so that
 * neither heap order nor id order alone is the expected order: shop 1 holds books 10..14 (11 the fiscal Ladenkasse,
 * 12 inactive), shop 2 holds the fiscal book 20, shop 3 has no book. Every call runs inside the engine's own
 * transaction, as the services run it; the repository's clock is [NOW].
 */
abstract class CashBookRecordRepositoryContract {
    abstract fun newEngine(): DatabaseEngine

    /** Cleanup that must run once the engine is closed (deleting a database file). */
    protected open fun afterEngineClosed() = Unit

    /**
     * What the engine's refusal of a second fiscal row says about `idx_cash_book_one_fiscal_per_shop`: PostgreSQL names
     * the index; SQLite names only the indexed column (`UNIQUE constraint failed: cash_book.shop_id`).
     */
    protected abstract val oneFiscalIndexViolation: String

    protected open fun newRepository(
        engine: DatabaseEngine,
        now: () -> LocalDateTime,
    ): CashBookRecordRepository = CashBookRecordRepositoryImpl(engine, now)

    private lateinit var engine: DatabaseEngine
    private lateinit var repository: CashBookRecordRepository

    @BeforeEach
    fun setUpContract() {
        engine = newEngine()
        repository = newRepository(engine) { NOW }
        (1L..3L).forEach { execute("INSERT INTO shop_info (shop_id) VALUES ($it)") }
        execute("INSERT INTO terminals (id) VALUES (5)")
        execute("INSERT INTO terminals (id) VALUES (6)")
        book(id = 20, shopId = 2, name = "Fremdkasse", fiscal = true)
        book(id = 14, name = "Wechselgeld", sortOrder = 1)
        book(id = 13, name = "Nebenkasse", kost1 = "K1", interval = "WEEKLY")
        book(id = 12, name = "Tresor", sortOrder = 1, active = false)
        book(
            id = 11,
            name = "Ladenkasse",
            fiscal = true,
            kost1 = "KST1",
            kost2 = "KST2",
            interval = "MONTHLY",
            terminalId = 5,
            createdAt = at(2026, 2, 28, 23, 59, 59, 999_999),
        )
        book(id = 10, name = "Bank", sortOrder = 2)
        inTransaction { engine.sql.resyncIdSequence("cash_book", "id") }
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

    @Suppress("LongParameterList")
    private fun book(
        id: Long,
        shopId: Long = 1,
        name: String,
        fiscal: Boolean = false,
        account: String = "1010",
        kost1: String? = null,
        kost2: String? = null,
        interval: String = "MANUAL",
        active: Boolean = true,
        sortOrder: Int = 0,
        terminalId: Long? = null,
        createdAt: LocalDateTime = at(2026, 3, 1, 0, 0),
    ) = execute(
        "INSERT INTO cash_book (id, shop_id, \"name\", is_fiscal, datev_account, kost1, kost2, close_interval, is_active, " +
            "sort_order, signing_terminal_id, created_at) VALUES ($id, $shopId, '$name', ${fiscal.literal()}, '$account', " +
            "${kost1.literal()}, ${kost2.literal()}, '$interval', ${active.literal()}, $sortOrder, ${terminalId.literal()}, " +
            "${createdAt.literal()})",
    )

    private fun countBooks(shopId: Long): Long =
        inTransaction {
            engine.driver
                .executeQuery(
                    null,
                    "SELECT COUNT(*) FROM cash_book WHERE shop_id = $shopId",
                    { cursor ->
                        cursor.next()
                        QueryResult.Value(checkNotNull(cursor.getLong(0)))
                    },
                    0,
                ).value
        }

    private fun List<CashBookRecord>.ids() = map { it.id }

    // --- reads ---

    @Test
    fun `findById returns every column as stored`() {
        val expected =
            CashBookRecord(
                id = 11,
                shopId = 1,
                name = "Ladenkasse",
                isFiscal = true,
                datevAccount = "1010",
                kost1 = "KST1",
                kost2 = "KST2",
                closeInterval = CashBookCloseInterval.MONTHLY,
                isActive = true,
                sortOrder = 0,
                signingTerminalId = 5,
                createdAt = at(2026, 2, 28, 23, 59, 59, 999_999),
            )
        assertEquals(expected, inTransaction { repository.findById(11) })
        assertNull(inTransaction { repository.findById(99) })
    }

    @Test
    fun `findByIds skips unknown ids and reads over 500 ids`() {
        val ids = (1000L..1500L).toList() + listOf(20L, 12L, 10L)
        val found = inTransaction { repository.findByIds(ids) }
        assertEquals(setOf(10L, 12L, 20L), found.keys)
        assertEquals("Fremdkasse", found.getValue(20).name)
        assertFalse(found.getValue(12).isActive)
        assertEquals(emptyMap(), inTransaction { repository.findByIds(emptyList()) })
    }

    @Test
    fun `fiscalIds names every fiscal book of every shop, ascending`() {
        assertEquals(listOf(11L, 20L), inTransaction { repository.fiscalIds() })
    }

    @Test
    fun `findByShop orders by sort_order then id and hides inactive unless asked`() {
        assertEquals(listOf(11L, 13L, 12L, 14L, 10L), inTransaction { repository.findByShop(1, includeInactive = true) }.ids())
        assertEquals(listOf(11L, 13L, 14L, 10L), inTransaction { repository.findByShop(1, includeInactive = false) }.ids())
        assertEquals(listOf(20L), inTransaction { repository.findByShop(2, includeInactive = false) }.ids())
        assertEquals(emptyList(), inTransaction { repository.findByShop(3, includeInactive = true) })
    }

    @Test
    fun `cash_book name round-trips`() {
        val name = "Süd-Kasse \"2\" ÄÖÜ ß"
        val created = inTransaction { repository.create(NewCashBook(3, name, false, "1020", null, null, CashBookCloseInterval.MANUAL)) }
        assertEquals(name, created.name)
        assertEquals(name, inTransaction { repository.findById(created.id) }?.name)
        assertEquals(listOf(name), inTransaction { repository.findByShop(3, includeInactive = true) }.map { it.name })
    }

    // --- the fiscal book ---

    @Test
    fun `fiscalBookFor creates the Ladenkasse once and returns it after`() {
        val first = inTransaction { repository.fiscalBookFor(3) }
        val expected =
            CashBookRecord(
                id = first.id,
                shopId = 3,
                name = "Ladenkasse",
                isFiscal = true,
                datevAccount = "1000",
                kost1 = null,
                kost2 = null,
                closeInterval = CashBookCloseInterval.MANUAL,
                isActive = true,
                sortOrder = 0,
                signingTerminalId = null,
                createdAt = NOW,
            )
        assertEquals(expected, first)
        assertTrue(first.id > 20, "a generated id, past the fixture ids: ${first.id}")
        assertEquals(expected, inTransaction { repository.fiscalBookFor(3) })
        assertEquals(expected, inTransaction { repository.findById(first.id) })
        assertEquals(1L, countBooks(3))
    }

    @Test
    fun `fiscalBookFor of a shop with a fiscal book creates nothing`() {
        assertEquals(11L, inTransaction { repository.fiscalBookFor(1) }.id)
        assertEquals(20L, inTransaction { repository.fiscalBookFor(2) }.id)
        assertEquals(5L, countBooks(1))
        assertEquals(1L, countBooks(2))
    }

    @Test
    fun `fiscalOf reads the fiscal book and creates none`() {
        assertEquals(11L, inTransaction { repository.fiscalOf(1) }?.id)
        assertEquals(20L, inTransaction { repository.fiscalOf(2) }?.id)
        assertEquals(null, inTransaction { repository.fiscalOf(3) })
        assertEquals(0L, countBooks(3))
    }

    // --- writes ---

    @Test
    fun `create stores a book as given, active, sort order 0, without signer, on the clock`() {
        val created =
            inTransaction {
                repository.create(NewCashBook(1, "Kasse 2", false, "1020", "KA", "KB", CashBookCloseInterval.QUARTERLY))
            }
        val expected =
            CashBookRecord(
                id = created.id,
                shopId = 1,
                name = "Kasse 2",
                isFiscal = false,
                datevAccount = "1020",
                kost1 = "KA",
                kost2 = "KB",
                closeInterval = CashBookCloseInterval.QUARTERLY,
                isActive = true,
                sortOrder = 0,
                signingTerminalId = null,
                createdAt = NOW,
            )
        assertEquals(expected, created)
        assertEquals(expected, inTransaction { repository.findById(created.id) })
        assertEquals(6L, countBooks(1))
    }

    @Test
    fun `create refuses a second fiscal book`() {
        val refusal =
            assertFailsWith<IllegalStateException> {
                inTransaction { repository.create(NewCashBook(1, "Zweite", true, "1000", null, null, CashBookCloseInterval.MANUAL)) }
            }
        assertEquals("Shop 1 already has a fiscal cash book (id=11)", refusal.message)
        assertEquals(5L, countBooks(1))
        // A fiscal book of another shop is no reason to refuse.
        val created = inTransaction { repository.create(NewCashBook(3, "Kasse", true, "1000", null, null, CashBookCloseInterval.MANUAL)) }
        assertTrue(created.isFiscal)
    }

    @Test
    fun `create checks for a fiscal book written earlier in the same transaction`() {
        val refusal =
            assertFailsWith<IllegalStateException> {
                inTransaction {
                    val first = repository.create(NewCashBook(3, "Kasse", true, "1000", null, null, CashBookCloseInterval.MANUAL))
                    check(first.isFiscal)
                    repository.create(NewCashBook(3, "Kasse 2", true, "1000", null, null, CashBookCloseInterval.MANUAL))
                }
            }
        assertTrue(refusal.message!!.startsWith("Shop 3 already has a fiscal cash book (id="), refusal.message)
        assertEquals(0L, countBooks(3))
    }

    @Test
    fun `the partial unique index refuses a second fiscal row inserted behind the check`() {
        val refusal = assertFailsWith<Throwable> { book(id = 30, name = "Zweite Ladenkasse", fiscal = true) }
        val messages = generateSequence(refusal) { it.cause }.mapNotNull { it.message }.toList()
        assertTrue(messages.any { oneFiscalIndexViolation in it }, "expected '$oneFiscalIndexViolation' in $messages")
        assertEquals(5L, countBooks(1))
        // Non-fiscal books are not affected by the partial index.
        book(id = 31, name = "Noch eine")
        assertEquals(6L, countBooks(1))
    }

    @Test
    fun `update writes every changed column`() {
        val change =
            CashBookChange(
                name = "Nebenkasse Nord",
                datevAccount = "1030",
                closeInterval = CashBookCloseInterval.QUARTERLY,
                kost1 = null,
                kost2 = "K2",
                isActive = false,
                sortOrder = 7,
            )
        val before = checkNotNull(inTransaction { repository.findById(13) })
        val updated = inTransaction { repository.update(13, change) }
        val expected =
            before.copy(
                name = "Nebenkasse Nord",
                datevAccount = "1030",
                closeInterval = CashBookCloseInterval.QUARTERLY,
                kost1 = null,
                kost2 = "K2",
                isActive = false,
                sortOrder = 7,
            )
        assertEquals(expected, updated)
        assertEquals(expected, inTransaction { repository.findById(13) })
        // Only book 13 changed.
        val others = inTransaction { repository.findByShop(1, includeInactive = true) }.filter { it.id != 13L }
        assertEquals(listOf("Ladenkasse", "Tresor", "Wechselgeld", "Bank"), others.map { it.name })
        assertNull(inTransaction { repository.update(99, change) })
    }

    @Test
    fun `setSigningTerminal sets and clears`() {
        assertTrue(inTransaction { repository.setSigningTerminal(11, 6) })
        assertEquals(6L, inTransaction { repository.findById(11) }?.signingTerminalId)
        assertEquals(null, inTransaction { repository.findById(13) }?.signingTerminalId)
        assertTrue(inTransaction { repository.setSigningTerminal(11, null) })
        assertNull(inTransaction { repository.findById(11) }?.signingTerminalId)
        assertFalse(inTransaction { repository.setSigningTerminal(99, 5) })
    }

    private companion object {
        val NOW = at(2026, 3, 14, 9, 26, 53, 589_793)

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
