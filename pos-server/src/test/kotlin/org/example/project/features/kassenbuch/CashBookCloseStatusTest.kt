package org.example.project.features.kassenbuch

import kotlinx.coroutines.runBlocking
import kotlinx.datetime.LocalDate
import kotlinx.datetime.LocalDateTime
import org.example.project.features.kassenbuch.data.repository.CashBookCloseRepositoryImpl
import org.example.project.features.kassenbuch.data.repository.CashBookRecordRepositoryImpl
import org.example.project.features.kassenbuch.data.repository.ZBonCloseReaderImpl
import org.example.project.features.kassenbuch.domain.CashBookCloseStatusResolver
import org.example.project.features.kassenbuch.domain.CloseKind
import org.example.project.testutils.seed.TestDbScope
import org.example.project.testutils.seed.closing.fiscalRows
import org.example.project.testutils.seed.closing.kassensturz
import org.example.project.utils.formatter.currentTimeStamp
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import java.math.BigDecimal
import java.util.UUID
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull

/**
 * Task 23 — the unified "when was this cash book last closed?" read model.
 *
 * Read-only: no test here writes through the resolver, only through fixtures it then reads back.
 */
@Tag("testdb")
class CashBookCloseStatusTest {
    private lateinit var db: TestDbScope
    private var shopId = 0L
    private lateinit var employeeId: UUID
    private val resolver by lazy {
        CashBookCloseStatusResolver(
            CashBookRecordRepositoryImpl(db.engine, ::currentTimeStamp),
            CashBookCloseRepositoryImpl(db.engine),
            ZBonCloseReaderImpl(db.engine),
        )
    }

    @BeforeEach
    fun setup() {
        db = TestDbScope.open()
        shopId = db.seed.shop().shopId
        employeeId = db.seed.admin().id
    }

    @AfterEach
    fun teardown() = db.close()

    private fun <T> read(block: () -> T): T = runBlocking { db.engine.transactor.run(block = block) }

    private fun seedKassensturz(
        bookId: Long,
        periodEnd: LocalDate,
        countedBalance: String = "495.00",
    ) = db.seed.kassensturz(bookId, periodEnd, employeeId, bookBalance = "500.00", countedBalance = countedBalance)

    @Test
    fun `lastClose reads the Z-Bon for a fiscal book`() {
        val fiscalBookId = db.seed.fiscalBook(shopId).id
        val zBonId = db.fiscalRows.zBonFullDay(shopId, employeeId)
        db.fiscalRows.updateZBon(zBonId, "closing_balance" to BigDecimal("321.50"))
        val zBonEndTime = currentTimeStamp().let { LocalDateTime(it.year, it.month, it.day, 23, 59, 59) }

        val result = read { resolver.lastClose(fiscalBookId) }

        assertNotNull(result, "a fiscal book with a Z-Bon must resolve a close status")
        assertEquals(CloseKind.Z_BON, result.closeKind, "the fiscal book must be closed via Z_BON")
        assertEquals(zBonEndTime, result.closedAt, "closedAt must be the Z-Bon's endTime")
        assertNull(
            result.countedBalance,
            "a Z-Bon computes its closing balance; nothing was physically counted",
        )
    }

    @Test
    fun `lastClose reads cash_book_close for a non-fiscal book`() {
        val tresor = db.seed.cashBook(shopId, "Tresor", false, "1010").id
        seedKassensturz(tresor, periodEnd = LocalDate(2026, 7, 31), countedBalance = "495.00")

        val result = read { resolver.lastClose(tresor) }

        assertNotNull(result, "a non-fiscal book with a Kassensturz must resolve a close status")
        assertEquals(CloseKind.KASSENSTURZ, result.closeKind, "a Tresor is closed via KASSENSTURZ")
        assertNotNull(result.countedBalance, "a Kassensturz always records a counted balance")
        assertEquals(
            0,
            BigDecimal("495.00").compareTo(result.countedBalance),
            "countedBalance must be the count recorded on the CashBookClose row",
        )
    }

    @Test
    fun `lastClose is null for a book that has never been closed`() {
        val tresor = db.seed.cashBook(shopId, "Tresor", false, "1010").id

        val result = read { resolver.lastClose(tresor) }

        assertNull(result, "a book with no Kassensturz and no Z-Bon must resolve to no close")
    }

    @Test
    fun `openPeriod starts the day after the last close`() {
        val tresor = db.seed.cashBook(shopId, "Tresor", false, "1010").id
        val periodEnd = LocalDate(2026, 7, 31)
        seedKassensturz(tresor, periodEnd = periodEnd)

        val range = read { resolver.openPeriod(tresor) }

        assertNotNull(range, "a closed book must have an open period")
        assertEquals(
            LocalDate(2026, 8, 1),
            range.start,
            "the open period must start the day AFTER the last close's periodEnd",
        )
        assertEquals(
            currentTimeStamp().date,
            range.endInclusive,
            "the open period must run through today",
        )
    }
}
