package org.example.project.features.kassenbuch

import io.ktor.http.HttpStatusCode
import kotlinx.coroutines.runBlocking
import org.example.project.core.config.ShopConfigurationManager
import org.example.project.core.domain.dto.kassenbuch.CashBookDto
import org.example.project.core.domain.dto.kassenbuch.KassenbuchDto
import org.example.project.core.domain.enums.kassenbuch.CashBookCloseInterval
import org.example.project.core.domain.enums.kassenbuch.KassenbuchEntryType
import org.example.project.core.error.PosErrorCode
import org.example.project.features.kassenbuch.data.repository.CashBookRecordRepositoryImpl
import org.example.project.features.kassenbuch.data.repository.KassenbuchRecordRepositoryImpl
import org.example.project.features.kassenbuch.data.service.CashBookServiceImpl
import org.example.project.infrastructure.errors.PosException
import org.example.project.testutils.seed.TestDbScope
import org.example.project.testutils.seed.currentBalance
import org.example.project.testutils.seed.kassenbuchEntry
import org.example.project.testutils.seed.nextBelegNr
import org.example.project.testutils.seed.operationAuditor
import org.example.project.utils.formatter.currentTimeStamp
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import java.math.BigDecimal
import java.util.UUID
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * Task 26 — cash-book CRUD. Covers [CashBookServiceImpl] directly; the route-mounting/permission
 * proof lives in [org.example.project.routes.CashBookCloseRoutesTest].
 */
@Tag("testdb")
class CashBookServiceTest {
    private lateinit var db: TestDbScope
    private val records by lazy { CashBookRecordRepositoryImpl(db.engine, ::currentTimeStamp) }
    private lateinit var employeeId: UUID
    private lateinit var service: CashBookServiceImpl
    private var shopId = 0L

    @BeforeEach
    fun setup() {
        db = TestDbScope.open()
        service =
            CashBookServiceImpl(
                books = records,
                kassenbuch = KassenbuchRecordRepositoryImpl(db.engine),
                shops = db.seed.repository(),
                terminals = db.seed.repository(),
                // The real manager: with no DEFAULT_CURRENCY row it falls back to "EUR", which is
                // exactly what the response should then carry.
                configManager = ShopConfigurationManager,
                auditor = db.seed.operationAuditor(),
                tx = db.engine.transactor,
            )
        shopId = db.seed.shop().shopId
        employeeId = db.seed.admin().id
    }

    @AfterEach
    fun teardown() = db.close()

    private fun deposit(
        bookId: Long,
        amount: String,
    ) {
        // The H2 fixture booked as `Employee.all().first()`; who books a deposit is irrelevant to these checks.
        db.seed.kassenbuchEntry(
            shopId = shopId,
            employeeId = employeeId,
            headerData =
                KassenbuchDto.KassenbuchData(
                    entryType = KassenbuchEntryType.CASH_DEPOSIT,
                    belegNr = db.seed.nextBelegNr(shopId, bookId),
                    vorzBetrag = amount,
                    belegDatum = "01.08.2026",
                    belegtext = "Test",
                    cashBookId = bookId,
                ),
            lineItemsData = listOf(KassenbuchDto.LineItemData(vorzBetrag = amount, ustSatz = null)),
        )
    }

    private fun updateRequest(
        name: String = "Tresor",
        datevAccount: String = "1010",
        isActive: Boolean = true,
        closeInterval: CashBookCloseInterval = CashBookCloseInterval.MANUAL,
        sortOrder: Int = 0,
    ) = CashBookDto.UpdateRequestDto(
        name = name,
        datevAccount = datevAccount,
        closeInterval = closeInterval,
        isActive = isActive,
        sortOrder = sortOrder,
    )

    // -------------------------------------------------------------------------
    // create
    // -------------------------------------------------------------------------

    @Test
    fun `create always produces a non-fiscal book`() {
        // CreateRequestDto structurally has no isFiscal field to get wrong — this proves the
        // service hardcodes isFiscal = false rather than defaulting it some other way. If the
        // service ever started honouring a caller-supplied fiscal flag (or defaulted to true),
        // this assertion would fail.
        val response =
            runBlocking {
                service.create(
                    CashBookDto.CreateRequestDto(name = "Tresor", datevAccount = "1010"),
                )
            }

        assertFalse(response.isFiscal, "a book created over HTTP must never be fiscal")
        val stored = db.seed.read { CashBookRecordRepositoryImpl(db.engine, ::currentTimeStamp).findById(response.id) } ?: error("book not persisted")
        assertFalse(stored.isFiscal)
    }

    // -------------------------------------------------------------------------
    // duplicate names (checklist 21.1)
    // -------------------------------------------------------------------------

    private fun assertNameTaken(block: suspend () -> Unit) {
        val refusal = assertFailsWith<PosException> { runBlocking { block() } }
        assertEquals(PosErrorCode.CASH_BOOK_NAME_ALREADY_TAKEN, refusal.code)
        assertEquals(HttpStatusCode.Conflict, refusal.httpStatus)
    }

    @Test
    fun `creating a second book with an existing name is refused with 409`() {
        runBlocking { service.create(CashBookDto.CreateRequestDto(name = "Tresor", datevAccount = "1010")) }

        // The live defect: the second POST answered 201 and produced two books called "Tresor".
        assertNameTaken { service.create(CashBookDto.CreateRequestDto(name = "Tresor", datevAccount = "1010")) }
        assertEquals(1, db.seed.read { records.findByShop(shopId, includeInactive = true).count { it.name == "Tresor" } })
    }

    @Test
    fun `the name comparison ignores case and surrounding blanks`() {
        runBlocking { service.create(CashBookDto.CreateRequestDto(name = "Tresor", datevAccount = "1010")) }

        assertNameTaken { service.create(CashBookDto.CreateRequestDto(name = "  tresor ", datevAccount = "1020")) }
    }

    @Test
    fun `the fiscal Ladenkasse's name cannot be reused`() {
        db.seed.fiscalBook(shopId)

        assertNameTaken { service.create(CashBookDto.CreateRequestDto(name = "LADENKASSE", datevAccount = "1010")) }
    }

    @Test
    fun `a deactivated book still holds its name`() {
        val old = db.seed.cashBook(shopId, "Nebenkasse", false, "1010").id
        runBlocking { service.update(old, updateRequest(name = "Nebenkasse", isActive = false)) }

        assertNameTaken { service.create(CashBookDto.CreateRequestDto(name = "Nebenkasse", datevAccount = "1020")) }
    }

    @Test
    fun `renaming onto another book's name is refused`() {
        db.seed.cashBook(shopId, "Tresor", false, "1010")
        val safe = db.seed.cashBook(shopId, "Safe", false, "1020").id

        assertNameTaken { service.update(safe, updateRequest(name = "Tresor", datevAccount = "1020")) }
    }

    @Test
    fun `a book may keep or re-case its own name`() {
        val tresor = db.seed.cashBook(shopId, "Tresor", false, "1010").id

        val response = runBlocking { service.update(tresor, updateRequest(name = " TRESOR ")) }

        assertEquals("TRESOR", response.name, "the stored name is trimmed")
    }

    // -------------------------------------------------------------------------
    // update — deactivation guards
    // -------------------------------------------------------------------------

    @Test
    fun `deactivating a book with a non-zero balance is refused`() {
        val tresor = db.seed.cashBook(shopId, "Tresor", false, "1010").id
        deposit(tresor, "50.00")

        // If the guard were missing, this update would succeed and silently strand the 50.00
        // balance in a book no longer visible to daily operation.
        assertFailsWith<PosException> {
            runBlocking { service.update(tresor, updateRequest(isActive = false)) }
        }
        Unit
    }

    @Test
    fun `deactivating an empty book succeeds`() {
        val tresor = db.seed.cashBook(shopId, "Tresor", false, "1010").id

        val response = runBlocking { service.update(tresor, updateRequest(isActive = false)) }

        assertFalse(response.isActive, "a zero-balance non-fiscal book must be deactivatable")
    }

    @Test
    fun `the fiscal book cannot be deactivated`() {
        val kasse = db.seed.fiscalBook(shopId).id

        // Zero balance on purpose — the guard must trip on isFiscal alone, not on balance. If the
        // service only checked balance, a fresh (zero-balance) fiscal book would wrongly pass.
        assertFailsWith<PosException> {
            runBlocking { service.update(kasse, updateRequest(name = "Ladenkasse", datevAccount = "1000", isActive = false)) }
        }
        Unit
    }

    // -------------------------------------------------------------------------
    // list
    // -------------------------------------------------------------------------

    @Test
    fun `list returns each book with its own balance`() {
        val tresor = db.seed.cashBook(shopId, "Tresor", false, "1010").id
        val safe = db.seed.cashBook(shopId, "Safe", false, "1020").id
        deposit(tresor, "50.00")
        deposit(safe, "500.00")

        val result = runBlocking { service.list() }

        val tresorDto = result.first { it.id == tresor }
        val safeDto = result.first { it.id == safe }
        assertEquals(0, BigDecimal("50.00").compareTo(BigDecimal(tresorDto.currentBalance)))
        assertEquals(0, BigDecimal("500.00").compareTo(BigDecimal(safeDto.currentBalance)))
        assertTrue(tresorDto.currentBalance != safeDto.currentBalance, "each book's balance must be independent")
    }

    @Test
    fun `every book carries the shop currency even with no entries`() {
        // The point of the field: a book with nothing booked in the client's viewed period still
        // has to render its balance in a unit, and the client must not have to guess one from an
        // unrelated payload.
        db.seed.cashBook(shopId, "Tresor", false, "1010")

        val result = runBlocking { service.list() }

        assertTrue(result.isNotEmpty())
        assertTrue(result.all { it.currency == "EUR" }, "currency must come from the shop config, not the entries")
    }

    @Test
    fun `a deactivated book is listed only when includeInactive is asked for`() {
        val tresor = db.seed.cashBook(shopId, "Tresor", false, "1010").id
        runBlocking { service.update(tresor, updateRequest(name = "Tresor", datevAccount = "1010", isActive = false)) }

        assertTrue(runBlocking { service.list() }.none { it.id == tresor }, "daily operation never offers a deactivated book")
        val all = runBlocking { service.list(includeInactive = true) }
        assertFalse(all.first { it.id == tresor }.isActive, "the management dialog needs it to re-activate it")
    }
}
