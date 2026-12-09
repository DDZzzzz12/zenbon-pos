package org.example.project.features.zBon

import io.ktor.http.HttpStatusCode
import kotlinx.coroutines.runBlocking
import kotlinx.datetime.LocalDateTime
import org.example.project.core.domain.enums.kassenbuch.CashBookCloseInterval
import org.example.project.core.domain.enums.setup.TseMode
import org.example.project.core.error.PosErrorCode
import org.example.project.db.DatabaseEngine
import org.example.project.db.sqlite.SqliteDrivers
import org.example.project.db.sqlite.SqliteEngine
import org.example.project.db.testing.SqliteTestFile
import org.example.project.features.kassenbuch.data.repository.CashBookRecordRepositoryImpl
import org.example.project.features.kassenbuch.data.service.ClosingTipPayoutPlan
import org.example.project.features.kassenbuch.domain.models.CashBookRecord
import org.example.project.features.kassenbuch.domain.models.NewCashBook
import org.example.project.features.kassenbuch.domain.repository.CashBookRecordRepository
import org.example.project.features.setup.domain.models.ShopInfoRecord
import org.example.project.features.setup.domain.repository.ShopInfoRepository
import org.example.project.features.zBon.data.service.ClosingEigenbelegForecaster
import org.example.project.features.zBon.data.service.ClosingRequest
import org.example.project.features.zBon.data.service.PrerenderedClosing
import org.example.project.features.zBon.data.service.ZBonClosingRows
import org.example.project.features.zBon.data.service.ZBonOpening
import org.example.project.features.zBon.domain.DrawerCashDerivation
import org.example.project.features.zBon.domain.KassenStammdatenSnapshot
import org.example.project.features.zBon.domain.OpenBusinessCheck
import org.example.project.fiscal.db.FiscalDatabase
import org.example.project.infrastructure.errors.PosException
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test
import java.lang.reflect.Proxy
import java.sql.SQLException
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

/**
 * The Ladenkasse pre-create of [PrerenderedClosing.close] (lead ruling Q7, follow-up 28) against a concurrent
 * `getClosingReadiness`, which creates the shop's fiscal book without `CASH_LEDGER`.
 *
 * The interleaves are staged on SQLite through a [CashBookRecordRepository] wrapper rather than raced, because the one
 * that reaches the catch needs the readiness insert to commit inside the closing's insert transaction: the wrapper's
 * first [CashBookRecordRepository.fiscalOf] answers what the closing's pre-read saw before readiness committed (no
 * book), and its [CashBookRecordRepository.fiscalBookFor] does what the closing's insert does once readiness committed
 * after the insert transaction's own read.
 *
 * [PrerenderedClosing] runs with `maxAttempts = 0`, so `close` returns from the pre-create straight to its 409
 * refusal without touching the forecaster (every collaborator of which is inert and would throw): a 409 means the
 * pre-create returned normally, any other failure is the pre-create's.
 */
@DisplayName("The closing's Ladenkasse pre-create against a concurrent getClosingReadiness")
class PrerenderedClosingLadenkasseRaceTest {
    private lateinit var file: SqliteTestFile
    private lateinit var engine: DatabaseEngine
    private lateinit var books: CashBookRecordRepository

    @BeforeEach
    fun setUp() {
        file = SqliteTestFile()
        engine = SqliteEngine(SqliteDrivers.openFile(file.path))
        FiscalDatabase.Schema.create(engine.driver)
        books = CashBookRecordRepositoryImpl(engine) { NOW }
        runBlocking { engine.transactor.run(write = true) { engine.driver.execute(null, "INSERT INTO shop_info (shop_id) VALUES ($SHOP)", 0) } }
    }

    @AfterEach
    fun tearDown() {
        engine.close()
        file.close()
    }

    @Test
    fun `readiness committing before the insert transaction's read leaves the one book it created`() {
        val readiness = readinessCreatesTheBook()
        val staged = StagedBooks(books, insert = { books.fiscalBookFor(it) })

        assertRefusedAfterThePreCreate(staged)

        assertEquals(1, staged.preReads, "the pre-read ran once and saw no book")
        assertEquals(listOf(readiness.id), fiscalBookIds(), "the closing found readiness's book and created none")
    }

    @Test
    fun `an insert that loses to readiness is rolled back and the closing uses readiness's book`() {
        val readiness = readinessCreatesTheBook()
        // Readiness committed after the insert transaction's read: the closing's insert runs on into the one-fiscal-book check.
        val staged = StagedBooks(books, insert = { books.create(FISCAL_BOOK.copy(shopId = it)) })

        assertRefusedAfterThePreCreate(staged)

        assertEquals(1, staged.inserts, "the closing tried its insert")
        assertEquals(listOf(readiness.id), fiscalBookIds(), "the losing insert was rolled back; readiness's book is the one left")
    }

    @Test
    fun `an insert failure with still no book afterwards is what the closing fails with`() {
        val failure = SQLException("insert refused", "23505")
        val staged = StagedBooks(books, insert = { throw failure })

        val thrown = assertFailsWith<SQLException> { close(staged) }

        assertTrue(thrown === failure || thrown.cause === failure, "the insert's own failure, not the 409: $thrown")
        assertEquals(emptyList(), fiscalBookIds(), "no book was created")
    }

    @Test
    fun `a shop that already has its book skips the pre-create`() {
        val existing = readinessCreatesTheBook()
        val staged = StagedBooks(books, insert = { error("no insert expected") }, staleFirstRead = false)

        assertRefusedAfterThePreCreate(staged)

        assertEquals(0, staged.inserts, "no insert transaction ran")
        assertEquals(listOf(existing.id), fiscalBookIds())
    }

    // ── rig ──────────────────────────────────────────────────────────────────────────────────────

    /** `getClosingReadiness`'s half: the shop's fiscal book, created and committed in its own transaction. */
    private fun readinessCreatesTheBook(): CashBookRecord = runBlocking { engine.transactor.run(write = true) { books.fiscalBookFor(SHOP) } }

    private fun assertRefusedAfterThePreCreate(staged: CashBookRecordRepository) {
        val refusal = assertFailsWith<PosException> { close(staged) }
        assertEquals(PosErrorCode.VALIDATION_FAILED, refusal.code)
        assertEquals(HttpStatusCode.Conflict, refusal.httpStatus, "past the pre-create, at the attempts' end: ${refusal.message}")
    }

    private fun close(staged: CashBookRecordRepository) {
        val closing = PrerenderedClosing(forecaster(), inert(), engine, shops(), staged, maxAttempts = 0)
        runBlocking { closing.close(request(), needsSigner = true) { error("no attempt may bind") } }
    }

    private fun fiscalBookIds(): List<Long> =
        runBlocking {
            engine.transactor.run { books.findByShop(SHOP, includeInactive = true).filter { it.isFiscal }.map { it.id } }
        }

    /**
     * [inner], except that its first [fiscalOf] answers null when [staleFirstRead] (the closing's pre-read, before
     * readiness committed) and [fiscalBookFor] runs [insert] (the closing's insert, in its own transaction).
     */
    private class StagedBooks(
        private val inner: CashBookRecordRepository,
        private val insert: (Long) -> CashBookRecord,
        private val staleFirstRead: Boolean = true,
    ) : CashBookRecordRepository by inner {
        var preReads = 0
        var inserts = 0

        override fun fiscalOf(shopId: Long): CashBookRecord? {
            if (preReads++ == 0 && staleFirstRead) return null
            return inner.fiscalOf(shopId)
        }

        override fun fiscalBookFor(shopId: Long): CashBookRecord {
            inserts++
            return insert(shopId)
        }
    }

    private fun shops(): ShopInfoRepository {
        val shop =
            ShopInfoRecord(
                shopId = SHOP,
                shopName = "Test Shop",
                companyName = null,
                shopAddress = "Teststrasse 1",
                shopCity = "Teststadt",
                zipCode = 12345,
                ustIdNr = null,
                shopCountry = "DE",
                shopPhone = "000",
                shopTaxNumber = null,
                shopBankName = null,
                shopBankBic = null,
                shopBankIBAN = null,
                shopEmail = null,
                shopTimezone = "Europe/Berlin",
                shopWebsite = null,
                restaurantMode = false,
                kioskMode = false,
                logoUrl = null,
                createAt = NOW,
            )
        return Proxy.newProxyInstance(ShopInfoRepository::class.java.classLoader, arrayOf(ShopInfoRepository::class.java)) { _, method, _ ->
            when (method.name) {
                "first" -> shop
                "toString" -> "OneShop"
                "hashCode" -> 0
                "equals" -> false
                else -> throw UnsupportedOperationException("ShopInfoRepository.${method.name} is not used here")
            }
        } as ShopInfoRepository
    }

    /** A forecaster over inert collaborators: `maxAttempts = 0` never reaches it, and a call would throw. */
    private fun forecaster(): ClosingEigenbelegForecaster {
        val opening = ZBonOpening(inert(), inert(), KassenStammdatenSnapshot.Sources(inert(), inert(), inert(), inert()))
        val rows = ZBonClosingRows(opening, inert(), inert(), inert(), inert(), inert(), inert(), inert(), inert(), inert(), inert(), inert())
        val drawer = DrawerCashDerivation(inert(), inert(), inert(), inert(), inert())
        val openBusiness = OpenBusinessCheck(inert(), inert(), inert(), inert())
        return ClosingEigenbelegForecaster(inert(), inert(), inert(), inert(), rows, drawer, openBusiness, inert(), inert())
    }

    private fun request() =
        ClosingRequest(
            employeeId = "00000000-0000-0000-0000-000000000001",
            deviceId = "test-device",
            payoutPlan = ClosingTipPayoutPlan.NONE,
            closingTopUp = null,
            counted = null,
            tseMode = TseMode.SIMULATION,
            transferConfigured = false,
            configuredTransferTargetId = null,
        )

    private inline fun <reified T : Any> inert(): T =
        Proxy.newProxyInstance(T::class.java.classLoader, arrayOf(T::class.java)) { _, method, _ ->
            when (method.name) {
                "toString" -> "Inert${T::class.simpleName}"
                "hashCode" -> 0
                "equals" -> false
                else -> throw UnsupportedOperationException("${T::class.simpleName}.${method.name} is not used here")
            }
        } as T

    private companion object {
        const val SHOP = 1L
        val NOW = LocalDateTime(2026, 3, 1, 12, 0)

        /** The Ladenkasse as `fiscalBookFor` creates it; its shop is filled in per call. */
        val FISCAL_BOOK =
            NewCashBook(
                shopId = 0,
                name = "Ladenkasse",
                isFiscal = true,
                datevAccount = "1000",
                kost1 = null,
                kost2 = null,
                closeInterval = CashBookCloseInterval.MANUAL,
            )
    }
}
