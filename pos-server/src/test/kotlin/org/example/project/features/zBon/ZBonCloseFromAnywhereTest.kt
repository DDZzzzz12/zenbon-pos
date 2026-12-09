package org.example.project.features.zBon

import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.example.project.core.config.ShopConfigurationManager
import org.example.project.core.domain.enums.kassenbuch.CashBookCloseInterval
import org.example.project.core.domain.enums.terminal.TerminalRole
import org.example.project.core.domain.enums.zBon.ClosingSignerProblem
import org.example.project.core.error.PosErrorCode
import org.example.project.features.kassenbuch.domain.repository.CashBookRecordRepository
import org.example.project.features.setup.database.tables.ConfigKey
import org.example.project.features.zBon.domain.ClosingSigner
import org.example.project.infrastructure.errors.PosException
import org.example.project.testutils.seed.closing.cashBookWithInterval
import org.example.project.testutils.seed.closing.fiscalRows
import org.example.project.testutils.seed.closing.headerIds
import org.example.project.testutils.seed.fiscal.count
import org.example.project.testutils.seed.fiscal.transactionAuditRows
import org.example.project.testutils.seed.rawSetting
import org.example.project.testutils.seed.zbon.ZBonServiceDay
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Any principal may close from the adminApp (a device that is not a till): a plain day needs no
 * signer; a closing with cash movements is signed by the till designated on the Ladenkasse, else the
 * calling till, else refused 409 before anything is written (spec 2026-10-09-zbon-close-anywhere).
 */
@DisplayName("Z-Bon close from anywhere: designated signer")
@Tag("testdb")
class ZBonCloseFromAnywhereTest {
    private val DEV = "test-device"
    private val ADMIN_WEB = "admin-web-4f1c"

    private val day = ZBonServiceDay(DEV, namedTill = true)
    private val db get() = day.db
    private val service get() = day.service
    private val admin get() = day.admin.toString()
    private val signed get() = day.signed

    private fun addSecondTill() {
        db.fiscalRows.terminal(
            clientId = "TER-002",
            deviceId = "dev-2",
            name = "Kasse 2",
            isActive = true,
            fiscal = true,
            tseClientRegistered = true,
            role = TerminalRole.CASHIER.name,
            shopId = day.shop,
        )
    }

    /** The fiscal book's signing till becomes the till with [clientId] (`CashBookRecordRepository.setSigningTerminal`). */
    private fun designate(clientId: String?) {
        val terminalId = clientId?.let { db.sql.long("SELECT id FROM terminals WHERE terminal_id = ?", it) }
        db.seed.write {
            val books = db.seed.repository<CashBookRecordRepository>()
            check(books.setSigningTerminal(books.fiscalBookFor(day.shop).id, terminalId))
        }
    }

    /** A Tresor as the daily Geldtransit target, the setting stored raw as the H2 test upserted it. */
    private fun configureDailyTransfer() {
        val tresorId =
            db.seed
                .cashBookWithInterval(
                    day.shop,
                    "Tresor",
                    isFiscal = false,
                    datevAccount = "1010",
                    closeInterval = CashBookCloseInterval.MANUAL,
                ).id
        db.seed.rawSetting(day.shop, ConfigKey.CASH_BOOK_TRANSFER_TARGET, JsonPrimitive(tresorId.toString()).toString())
        runBlocking { ShopConfigurationManager.refreshConfiguration() }
    }

    @Test
    fun `the adminApp closes a plain day with nothing designated`() {
        val z = runBlocking { service.createReport(admin, ADMIN_WEB) }
        assertEquals(1, z.zbonNummer)
        assertTrue(signed.isEmpty())
    }

    @Test
    fun `the adminApp's counted closing is refused without a designation, and nothing is written`() {
        val e =
            assertFailsWith<PosException> {
                runBlocking { service.createReport(admin, ADMIN_WEB, countedAmount = "118.00") }
            }
        assertEquals(PosErrorCode.ZBON_SIGNER_NOT_DESIGNATED, e.code)
        assertEquals(0L, db.count("zbon"), "no Z-Bon row")
        assertEquals(0, db.headerIds().size, "nothing booked")
        assertTrue(signed.isEmpty())
        Unit
    }

    @Test
    fun `with a designated till the adminApp's movements are signed by that till`() {
        addSecondTill()
        designate("TER-002")
        runBlocking { service.createReport(admin, ADMIN_WEB, countedAmount = "118.00") }
        assertEquals(listOf("TER-002"), signed.map { it.third })
    }

    @Test
    fun `a designated till outranks the calling till`() {
        addSecondTill()
        designate("TER-002")
        runBlocking { service.createReport(admin, DEV, countedAmount = "118.00") }
        assertEquals(listOf("TER-002"), signed.map { it.third })
    }

    @Test
    fun `an unfit designated till is a refusal, not a fallback to the calling till`() {
        addSecondTill()
        designate("TER-002")
        db.seed.rows.update("terminals", mapOf("is_active" to false), mapOf("terminal_id" to "TER-002"))
        val e =
            assertFailsWith<PosException> {
                runBlocking { service.createReport(admin, DEV, countedAmount = "118.00") }
            }
        assertEquals(PosErrorCode.ZBON_SIGNER_UNAVAILABLE, e.code)
        assertEquals(0L, db.count("zbon"))
        Unit
    }

    @Test
    fun `a configured daily Geldtransit needs a signer even on a plain adminApp closing`() {
        configureDailyTransfer()
        val e = assertFailsWith<PosException> { runBlocking { service.createReport(admin, ADMIN_WEB) } }
        assertEquals(PosErrorCode.ZBON_SIGNER_NOT_DESIGNATED, e.code)
        assertEquals(0L, db.count("zbon"), "a refusal consumes no Z-Bon")
        Unit
    }

    @Test
    fun `a closing at a till without a designation behaves as before`() {
        runBlocking { service.createReport(admin, DEV, countedAmount = "118.00") }
        assertEquals(listOf("client-1"), signed.map { it.third })
    }

    /** The single CREATE_REPORT audit row's after_state, parsed. */
    private fun closingAuditState(): JsonObject {
        val row = db.transactionAuditRows().single { it.operation == "CREATE_REPORT" }
        return Json.parseToJsonElement(row.afterState!!).jsonObject
    }

    @Test
    fun `the closing's audit row names the designated till that signed the adminApp's movements`() {
        addSecondTill()
        designate("TER-002")
        val z = runBlocking { service.createReport(admin, ADMIN_WEB, countedAmount = "118.00") }
        val state = closingAuditState()
        assertEquals("TER-002", state["signingClientId"]!!.jsonPrimitive.content)
        assertEquals(ClosingSigner.Source.DESIGNATED_TILL.name, state["signingClientSource"]!!.jsonPrimitive.content)
        assertEquals(z.zbonNummer.toString(), state["report"]!!.jsonObject["zbonNummer"]!!.jsonPrimitive.content, "the report stays recorded")
        assertEquals(signed.map { it.third }.distinct(), listOf(state["signingClientId"]!!.jsonPrimitive.content), "the audited signer is the one that signed")
    }

    @Test
    fun `the closing's audit row names the calling till when nothing is designated`() {
        runBlocking { service.createReport(admin, DEV, countedAmount = "118.00") }
        val state = closingAuditState()
        assertEquals("client-1", state["signingClientId"]!!.jsonPrimitive.content)
        assertEquals(ClosingSigner.Source.CALLING_TILL.name, state["signingClientSource"]!!.jsonPrimitive.content)
    }

    @Test
    fun `a plain closing's audit row records that no signer was needed`() {
        runBlocking { service.createReport(admin, ADMIN_WEB) }
        val state = closingAuditState()
        assertEquals(JsonNull, state["signingClientId"])
        assertEquals(ClosingSigner.NO_SIGNER_NEEDED, state["signingClientSource"]!!.jsonPrimitive.content)
    }

    @Test
    fun `readiness at a till without a designation names the till`() {
        val r = runBlocking { service.getClosingReadiness(DEV) }
        assertEquals("Kasse 1", r.signerName)
        assertNull(r.signerProblem)
        assertFalse(r.dailyTransferConfigured)
        assertEquals("EUR", r.currency)
    }

    @Test
    fun `readiness carries the shop's configured currency`() {
        db.seed.rawSetting(day.shop, ConfigKey.DEFAULT_CURRENCY, JsonObject(mapOf("currency" to JsonPrimitive("CHF"))).toString())
        runBlocking { ShopConfigurationManager.refreshConfiguration() }
        assertEquals("CHF", runBlocking { service.getClosingReadiness(ADMIN_WEB) }.currency)
    }

    @Test
    fun `readiness in the adminApp without a designation reports NOT_DESIGNATED`() {
        assertEquals(ClosingSignerProblem.NOT_DESIGNATED, runBlocking { service.getClosingReadiness(ADMIN_WEB) }.signerProblem)
    }

    @Test
    fun `readiness reports a configured daily transfer`() {
        configureDailyTransfer()
        val r = runBlocking { service.getClosingReadiness(ADMIN_WEB) }
        assertTrue(r.dailyTransferConfigured)
        assertTrue(r.blocksClosing)
    }

    // ---------------------------------------------------------------- fixtures

    @BeforeEach
    fun setup() = day.open()

    @AfterEach
    fun teardown() = day.close()
}
