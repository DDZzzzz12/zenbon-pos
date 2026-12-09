package org.example.project.features.kassenbuch

import io.ktor.http.HttpStatusCode
import kotlinx.coroutines.runBlocking
import org.example.project.core.config.ShopConfigurationManager
import org.example.project.core.domain.dto.kassenbuch.CashBookDto
import org.example.project.core.domain.dto.kassenbuch.KassenbuchDto
import org.example.project.core.domain.dto.tse.TseConfigDto
import org.example.project.core.domain.enums.kassenbuch.CashBookCloseInterval
import org.example.project.core.domain.enums.kassenbuch.KassenbuchEntryType
import org.example.project.core.domain.enums.setup.TseMode
import org.example.project.core.domain.enums.terminal.TerminalRole
import org.example.project.core.error.PosErrorCode
import org.example.project.features.kassenbuch.data.repository.CashBookRecordRepositoryImpl
import org.example.project.features.kassenbuch.data.repository.KassenbuchRecordRepositoryImpl
import org.example.project.features.kassenbuch.data.service.CashBookServiceImpl
import org.example.project.features.kassenbuch.domain.SigningTerminalEligibility
import org.example.project.features.kassenbuch.domain.models.NewCashBook
import org.example.project.features.terminal.domain.repository.TerminalRepository
import org.example.project.infrastructure.di.reposModuleOn
import org.example.project.infrastructure.di.serializationModule
import org.example.project.infrastructure.errors.PosException
import org.example.project.testutils.seed.TestDbScope
import org.example.project.testutils.seed.closing.fiscalRows
import org.example.project.testutils.seed.kassenbuchEntry
import org.example.project.testutils.seed.nextBelegNr
import org.example.project.testutils.seed.operationAuditor
import org.example.project.testutils.seed.terminal
import org.example.project.utils.errorHandling.ExceptionConverter
import org.example.project.utils.formatter.currentTimeStamp
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import org.koin.core.context.GlobalContext
import org.koin.core.context.startKoin
import java.util.UUID
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

/**
 * [CashBookServiceImpl] over the record repositories, the platform [org.example.project.features.terminal.domain.repository.TerminalRepository]
 * and [org.example.project.utils.errorHandling.OperationAuditor], on its own TestDb database: the refusals keep
 * their code, status and text, and the signing-terminal designation writes exactly one audit row per attempt.
 */
@Tag("testdb")
class CashBookServiceRecordTest {
    private lateinit var db: TestDbScope
    private val engine get() = db.engine
    private val books by lazy { CashBookRecordRepositoryImpl(engine, ::currentTimeStamp) }
    private lateinit var service: CashBookServiceImpl
    private var shopId = 0L
    private lateinit var adminId: UUID

    private data class Till(
        val id: Long,
        val clientId: String,
    )

    @BeforeEach
    fun setup() {
        db = TestDbScope.open()
        GlobalContext.getOrNull()?.let { GlobalContext.stopKoin() }
        startKoin { modules(serializationModule, reposModuleOn { db.engine }) }
        shopId = db.seed.shop().shopId
        adminId = db.seed.admin().id
        runBlocking {
            ShopConfigurationManager.setTseConfig(TseConfigDto.TseConfig(mode = TseMode.NORMAL, timeAdminPin = "12345"))
        }
        service =
            CashBookServiceImpl(
                books = books,
                kassenbuch = KassenbuchRecordRepositoryImpl(engine),
                shops = db.seed.repository(),
                terminals = db.seed.repository(),
                configManager = ShopConfigurationManager,
                auditor = db.seed.operationAuditor(),
                tx = engine.transactor,
            )
    }

    @AfterEach
    fun teardown() {
        runBlocking {
            ShopConfigurationManager.setTseConfig(TseConfigDto.TseConfig(mode = TseMode.DISABLED, timeAdminPin = "12345"))
        }
        GlobalContext.getOrNull()?.let { GlobalContext.stopKoin() }
        db.close()
    }

    private fun newBook(name: String): Long =
        db.seed.write {
            books
                .create(
                    NewCashBook(
                        shopId = shopId,
                        name = name,
                        isFiscal = false,
                        datevAccount = "1010",
                        kost1 = null,
                        kost2 = null,
                        closeInterval = CashBookCloseInterval.MANUAL,
                    ),
                ).id
        }

    private fun fiscalBookId(): Long = db.seed.write { books.fiscalBookFor(shopId).id }

    private fun deposit(
        bookId: Long,
        amount: String,
    ) {
        db.seed.kassenbuchEntry(
            shopId = shopId,
            employeeId = adminId,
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

    private fun till(
        role: TerminalRole = TerminalRole.CASHIER,
        ofShop: Long? = shopId,
    ): Till {
        val clientId = "TER-${System.nanoTime() % 100000}"
        val id =
            db.fiscalRows.terminal(
                clientId = clientId,
                deviceId = "dev-${System.nanoTime()}",
                name = "Kasse",
                isActive = true,
                fiscal = true,
                tseClientRegistered = true,
                role = role.name,
                shopId = ofShop,
            )
        return Till(id, clientId)
    }

    private fun update(
        bookId: Long,
        name: String,
        isActive: Boolean = true,
    ) = runBlocking {
        service.update(
            bookId,
            CashBookDto.UpdateRequestDto(
                name = name,
                datevAccount = "1010",
                closeInterval = CashBookCloseInterval.MANUAL,
                isActive = isActive,
            ),
        )
    }

    private fun refusal(block: suspend () -> Unit): PosException = assertFailsWith<PosException> { runBlocking { block() } }

    private data class AuditRow(
        val entityType: String,
        val entityId: String,
        val entityName: String?,
        val afterState: String?,
    )

    private fun signingAuditRows(): List<AuditRow> =
        db.sql
            .rows(
                "SELECT entity_type, entity_id, entity_name, after_state FROM transaction_audit_log WHERE operation = ? ORDER BY id",
                "SET_CASH_BOOK_SIGNING_TERMINAL",
            ).map { AuditRow(it["entity_type"] as String, it["entity_id"] as String, it["entity_name"] as String?, it["after_state"] as String?) }

    @Test
    fun `create, update and deactivate refuse exactly as before`() {
        val created = runBlocking { service.create(CashBookDto.CreateRequestDto(name = " Tresor ", datevAccount = "1010", kost1 = "K1")) }
        assertEquals("Tresor", created.name, "the stored name is trimmed")
        assertEquals("K1", created.kost1)
        assertEquals(false, created.isFiscal)
        assertEquals("0.00", created.currentBalance)

        val duplicate = refusal { service.create(CashBookDto.CreateRequestDto(name = "  tRESOR ", datevAccount = "1020")) }
        assertEquals(PosErrorCode.CASH_BOOK_NAME_ALREADY_TAKEN, duplicate.code)
        assertEquals(HttpStatusCode.Conflict, duplicate.httpStatus)
        assertEquals("A cash book named 'Tresor' already exists (id=${created.id})", duplicate.message)

        val safe = newBook("Safe")
        update(safe, "Safe", isActive = false)
        val renamed = refusal { update(created.id, " safe ") }
        assertEquals(PosErrorCode.CASH_BOOK_NAME_ALREADY_TAKEN, renamed.code)
        assertEquals("A cash book named 'Safe' already exists (id=$safe, deactivated)", renamed.message)

        val fiscal = fiscalBookId()
        val fiscalRefusal = refusal { update(fiscal, "Ladenkasse", isActive = false) }
        assertEquals(PosErrorCode.VALIDATION_FAILED, fiscalRefusal.code)
        assertEquals(HttpStatusCode.UnprocessableEntity, fiscalRefusal.httpStatus)
        assertEquals("'Ladenkasse' is the fiscal Ladenkasse and can never be deactivated", fiscalRefusal.message)

        deposit(created.id, "50.00")
        val balanceRefusal = refusal { update(created.id, "Tresor", isActive = false) }
        assertEquals(PosErrorCode.VALIDATION_FAILED, balanceRefusal.code)
        assertEquals(HttpStatusCode.UnprocessableEntity, balanceRefusal.httpStatus)
        assertEquals("Cannot deactivate 'Tresor': its balance is 50.00, not zero", balanceRefusal.message)

        val missing = refusal { update(9999L, "Nirgends") }
        assertEquals(PosErrorCode.RESOURCE_NOT_FOUND, missing.code)
        assertEquals("Cash book with id=9999 not found", missing.message)

        val listed = runBlocking { service.list(true) }
        assertEquals(mapOf(created.id to "50.00", safe to "0.00", fiscal to "0.00"), listed.associate { it.id to it.currentBalance })
        assertEquals(listed.map { it.id }.sorted(), listed.map { it.id }, "sort order 0 throughout, so id order")
        assertEquals(listOf(created.id, fiscal).sorted(), runBlocking { service.list(false) }.map { it.id })
    }

    @Test
    fun `setSigningTerminal writes one SET_CASH_BOOK_SIGNING_TERMINAL audit row on success and one on refusal`() {
        val fiscal = fiscalBookId()
        val kasse = till()

        val response = runBlocking { service.setSigningTerminal(fiscal, kasse.id, adminId.toString(), "dev-x") }
        assertEquals(kasse.id, response.signingTerminalId)
        assertEquals("Kasse", response.signingTerminalName)
        assertEquals(
            listOf(AuditRow("CASH_BOOK", fiscal.toString(), "Ladenkasse", "signingTerminalId=${kasse.id}")),
            signingAuditRows(),
        )

        val station = till(role = TerminalRole.ORDER_STATION)
        val refused = refusal { service.setSigningTerminal(fiscal, station.id, adminId.toString(), "dev-x") }
        assertEquals(PosErrorCode.CASH_BOOK_SIGNER_INELIGIBLE, refused.code)
        assertEquals("terminal ${station.clientId}: not a CASHIER till", refused.message)

        val rows = signingAuditRows()
        assertEquals(2, rows.size, "one row per attempt: $rows")
        assertEquals("CASH_BOOK", rows[1].entityType)
        assertEquals(ExceptionConverter.FAILED_ENTITY_ID, rows[1].entityId)
        assertEquals(ExceptionConverter.FAILED_ENTITY_NAME, rows[1].entityName)
        assertEquals(kasse.id, db.seed.read { books.findById(fiscal)!!.signingTerminalId }, "the refusal changed nothing")
    }

    @Test
    fun `a terminal of another shop is ineligible`() {
        val fiscal = fiscalBookId()
        val own = till()
        val foreign = till(ofShop = db.seed.shop().shopId)
        val unassigned = till(ofShop = null)

        val terminals = db.seed.repository<TerminalRepository>()
        val foreignRecord = db.seed.read { terminals.findById(foreign.id)!! }
        assertEquals("belongs to another shop", SigningTerminalEligibility.reasonIneligible(foreignRecord, shopId, TseMode.NORMAL))

        assertEquals(
            listOf(own.id, unassigned.id),
            runBlocking { service.signingTerminalCandidates(fiscal) }.map { it.terminalId },
        )
        val refused = refusal { service.setSigningTerminal(fiscal, foreign.id, adminId.toString(), "dev-x") }
        assertEquals(PosErrorCode.CASH_BOOK_SIGNER_INELIGIBLE, refused.code)
        assertEquals(HttpStatusCode.Conflict, refused.httpStatus)
        assertEquals("terminal ${foreign.clientId}: belongs to another shop", refused.message)
    }
}
