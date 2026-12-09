package org.example.project.features.kassenbuch

import kotlinx.coroutines.runBlocking
import org.example.project.core.config.ShopConfigurationManager
import org.example.project.core.domain.dto.kassenbuch.CashBookDto
import org.example.project.core.domain.dto.tse.TseConfigDto
import org.example.project.core.domain.enums.setup.TseMode
import org.example.project.core.domain.enums.terminal.TerminalRole
import org.example.project.core.error.PosErrorCode
import org.example.project.features.kassenbuch.data.repository.CashBookRecordRepositoryImpl
import org.example.project.features.kassenbuch.data.repository.KassenbuchRecordRepositoryImpl
import org.example.project.features.kassenbuch.data.service.CashBookServiceImpl
import org.example.project.infrastructure.di.reposModuleOn
import org.example.project.infrastructure.di.serializationModule
import org.example.project.infrastructure.errors.PosException
import org.example.project.testutils.seed.TestDbScope
import org.example.project.testutils.seed.closing.fiscalRows
import org.example.project.testutils.seed.operationAuditor
import org.example.project.testutils.seed.terminal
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
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Designating the Ladenkasse's signing till: [CashBookServiceImpl.setSigningTerminal] and the candidate list. */
@Tag("testdb")
class CashBookSigningTerminalTest {
    private lateinit var db: TestDbScope
    private lateinit var service: CashBookServiceImpl
    private var shopId = 0L
    private lateinit var adminId: UUID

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
                books = CashBookRecordRepositoryImpl(db.engine, ::currentTimeStamp),
                kassenbuch = KassenbuchRecordRepositoryImpl(db.engine),
                shops = db.seed.repository(),
                terminals = db.seed.repository(),
                configManager = ShopConfigurationManager,
                auditor = db.seed.operationAuditor(),
                tx = db.engine.transactor,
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

    private fun till(
        role: TerminalRole = TerminalRole.CASHIER,
        active: Boolean = true,
    ): Long =
        db.fiscalRows.terminal(
            clientId = "TER-${System.nanoTime() % 100000}",
            deviceId = "dev-${System.nanoTime()}",
            name = "Kasse",
            isActive = active,
            fiscal = true,
            tseClientRegistered = true,
            role = role.name,
            shopId = shopId,
        )

    private fun fiscalBookId(): Long = db.seed.fiscalBook(shopId).id

    private fun designate(
        bookId: Long,
        terminalId: Long?,
    ) = runBlocking { service.setSigningTerminal(bookId, terminalId, adminId.toString(), "dev-x") }

    @Test
    fun `designating an eligible till stores it and the response names it`() {
        val kasse = till()
        val r = designate(fiscalBookId(), kasse)
        assertEquals(kasse, r.signingTerminalId)
        assertEquals("Kasse", r.signingTerminalName)
    }

    @Test
    fun `null clears it`() {
        val fiscal = fiscalBookId()
        designate(fiscal, till())
        assertNull(designate(fiscal, null).signingTerminalId)
    }

    @Test
    fun `a non-fiscal book is refused`() {
        val tresor = runBlocking { service.create(CashBookDto.CreateRequestDto(name = "Tresor", datevAccount = "1010")) }
        val e = assertFailsWith<PosException> { designate(tresor.id, till()) }
        assertEquals(PosErrorCode.CASH_BOOK_SIGNER_INELIGIBLE, e.code)
        Unit
    }

    @Test
    fun `an order station is refused with the reason`() {
        val e = assertFailsWith<PosException> { designate(fiscalBookId(), till(role = TerminalRole.ORDER_STATION)) }
        assertEquals(PosErrorCode.CASH_BOOK_SIGNER_INELIGIBLE, e.code)
        assertTrue(e.message!!.contains("CASHIER"), e.message)
        Unit
    }

    @Test
    fun `candidates list only eligible tills`() {
        val ok = till()
        till(role = TerminalRole.ORDER_STATION)
        till(active = false)
        assertEquals(listOf(ok), runBlocking { service.signingTerminalCandidates(fiscalBookId()) }.map { it.terminalId })
    }

    @Test
    fun `a change writes one audit row`() {
        designate(fiscalBookId(), till())
        val rows = db.sql.long("SELECT count(*) FROM transaction_audit_log WHERE operation = ?", "SET_CASH_BOOK_SIGNING_TERMINAL")
        assertEquals(1L, rows)
    }
}
