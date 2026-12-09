package org.example.project.features.kassenbuch

import io.ktor.client.HttpClient
import io.ktor.client.request.bearerAuth
import io.ktor.client.request.post
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpStatusCode
import org.example.project.core.domain.dto.kassenbuch.CashBookDto
import org.example.project.core.domain.dto.kassenbuch.KassenbuchDto
import org.example.project.core.domain.dto.report.ZBonDto
import org.example.project.core.domain.enums.kassenbuch.KassenbuchEntryType
import org.example.project.core.domain.enums.zBon.TipPayoutMethod
import org.example.project.core.locks.FiscalLocks
import org.example.project.db.DatabaseEngine
import org.example.project.db.LockKey
import org.example.project.db.WriteLock
import org.example.project.features.bill.data.service.BillNumberTracker
import org.example.project.features.kassenbuch.domain.service.CashBookCloseService
import org.example.project.features.kassenbuch.domain.service.CashBookTransferService
import org.example.project.features.kassenbuch.domain.service.KassenbuchService
import org.example.project.testutils.TestAuthHelper
import org.example.project.testutils.seed.SeededTippedDay.Sale
import org.example.project.testutils.seed.TestDbScope
import org.example.project.testutils.seed.closing.ClosingTippedDay
import org.example.project.testutils.seed.closing.documentRow
import org.example.project.testutils.testApp
import org.example.project.testutils.testJson
import org.example.project.utils.formatter.currentTimeStamp
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import org.koin.core.context.GlobalContext
import org.koin.dsl.module
import java.math.BigDecimal
import java.util.Collections
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * Every writer of the fiscal cash ledger takes `FiscalLocks.CASH_LEDGER` (5000), and takes it before any other
 * `WriteLock` key of its call; none takes the retired id 1.
 *
 * The engine is replaced in Koin by one that records each `WriteLock` key and delegates to the test's TestDb engine,
 * so the test also proves DI hands the services Koin's engine rather than their default.
 * `KassenbuchCreateSignedEntryAdvisoryLockTest` proves the lock blocks.
 */
@DisplayName("every cash-ledger writer takes FiscalLocks.CASH_LEDGER first")
@Tag("testdb")
class CashLedgerLockSitesTest {
    private val deviceId = "cash-ledger-lock-device"
    private lateinit var db: TestDbScope
    private val fixture by lazy { ClosingTippedDay(db.seed, deviceId, "CLL") }
    private val cashDay = listOf(Sale("anna", "5.00"))
    private val keys: MutableList<Long> = Collections.synchronizedList(mutableListOf())
    private val recordingEngine = module { single<DatabaseEngine> { RecordingEngine(db.engine, keys) } }

    @AfterEach
    fun resetBillNumberTracker() = BillNumberTracker.clearAll()

    @Test
    fun `createEntry takes the cash-ledger lock first`() =
        ledgerApp { _ ->
            assertTakesCashLedgerFirst { book(KassenbuchEntryType.CASH_DEPOSIT, "10.00", cashBookId = null) }
        }

    @Test
    fun `createCorrection takes the cash-ledger lock first`() =
        ledgerApp { _ ->
            val deposit = book(KassenbuchEntryType.CASH_DEPOSIT, "10.00", cashBookId = null)
            assertTakesCashLedgerFirst {
                kassenbuch().createCorrection(
                    employeeId = admin(),
                    deviceId = deviceId,
                    headerId = deposit,
                    request =
                        KassenbuchDto.CorrectEntryRequestDto(
                            reason = "Betrag falsch",
                            correctedEntry = entry(KassenbuchEntryType.CASH_DEPOSIT, "4.00", cashBookId = null),
                            replacementDocumentId = newDocument(),
                        ),
                )
            }
        }

    @Test
    fun `recordCashCount takes the cash-ledger lock first`() =
        ledgerApp { _ ->
            val expected = BigDecimal(kassenbuch().getCashCountExpectation().expectedCash)
            assertTakesCashLedgerFirst {
                kassenbuch().recordCashCount(admin(), deviceId, KassenbuchDto.CashCountRequestDto(expected.add(BigDecimal("1.00")).toPlainString()))
            }
        }

    @Test
    fun `a bank-payroll tip settlement takes the cash-ledger lock first`() =
        ledgerApp { client ->
            val zBon = close(client)
            assertTakesCashLedgerFirst { kassenbuch().payOutEmployeeTip(admin(), deviceId, zBon.id, bankPayroll("5.00")) }
        }

    @Test
    fun `reversing a bank-payroll tip settlement takes the cash-ledger lock first`() =
        ledgerApp { client ->
            val zBon = close(client)
            val settled = kassenbuch().payOutEmployeeTip(admin(), deviceId, zBon.id, bankPayroll("5.00"))
            val payoutId = assertNotNull(settled.payoutId)
            assertTakesCashLedgerFirst {
                kassenbuch().reverseEmployeeTipSettlement(admin(), deviceId, zBon.id, payoutId, ZBonDto.ReverseTipPayoutRequestDto(reason = "doch bar"))
            }
        }

    @Test
    fun `createTransfer takes the cash-ledger lock first`() =
        ledgerApp { _ ->
            val (tresor, bank) = twoFundedBooks()
            assertTakesCashLedgerFirst { transfer(tresor, bank) }
        }

    @Test
    fun `reverseTransfer takes the cash-ledger lock first`() =
        ledgerApp { _ ->
            val (tresor, bank) = twoFundedBooks()
            val transferId = transfer(tresor, bank).transferId
            assertTakesCashLedgerFirst {
                GlobalContext.get().get<CashBookTransferService>().reverseTransfer(admin(), deviceId, transferId, "Fehlbuchung")
            }
        }

    @Test
    fun `closing a cash book takes the cash-ledger lock first`() =
        ledgerApp { _ ->
            val tresor = fixture.createBook("Tresor")
            fixture.fund(tresor, "10.00")
            val closes = GlobalContext.get().get<CashBookCloseService>()
            assertTakesCashLedgerFirst { closes.close(admin(), tresor, BigDecimal("9.50")) }
        }

    @Test
    fun `the Z-Bon closing takes the cash-ledger lock first`() =
        ledgerApp { client ->
            fixture.routeTakingsToSafe()
            try {
                val token = TestAuthHelper.loginAs(client, "admin", deviceId = deviceId)
                assertTakesCashLedgerFirst {
                    val response = client.post("/api/z-bon") { bearerAuth(token) }
                    assertEquals(HttpStatusCode.Created, response.status, "closing failed: ${response.bodyAsText()}")
                }
            } finally {
                fixture.stopRoutingToSafe()
            }
        }

    // ---------------------------------------------------------------- helpers

    private fun ledgerApp(block: suspend (HttpClient) -> Unit) =
        TestDbScope.open().use { scope ->
            db = scope
            testApp(
                setupData = { fixture.seed(cashDay) },
                overrides = listOf(recordingEngine),
                engine = { scope.engine },
            ) { client -> block(client) }
        }

    private suspend fun assertTakesCashLedgerFirst(call: suspend () -> Unit) {
        keys.clear()
        call()
        val taken = synchronized(keys) { keys.toList() }
        assertTrue(taken.isNotEmpty(), "the call took no WriteLock key at all: the engine Koin holds was not used")
        assertEquals(FiscalLocks.CASH_LEDGER.id, taken.first(), "the first WriteLock key of the call; all keys: $taken")
        assertTrue(RETIRED_LOCK_ID !in taken, "the retired advisory id 1 was taken: $taken")
    }

    private suspend fun close(client: HttpClient): ZBonDto.ZBonResponseDto {
        val token = TestAuthHelper.loginAs(client, "admin", deviceId = deviceId)
        val response = client.post("/api/z-bon") { bearerAuth(token) }
        assertEquals(HttpStatusCode.Created, response.status, "closing failed: ${response.bodyAsText()}")
        return testJson.decodeFromString(ZBonDto.ZBonResponseDto.serializer(), response.bodyAsText())
    }

    private fun bankPayroll(amount: String) =
        ZBonDto.CreateTipPayoutRequestDto(employeeId = fixture.waiters.getValue("anna").toString(), amount = amount, method = TipPayoutMethod.BANK_PAYROLL)

    private fun twoFundedBooks(): Pair<Long, Long> {
        val tresor = fixture.createBook("Tresor")
        val bank = fixture.createBook("Bank")
        fixture.fund(tresor, "10.00")
        return tresor to bank
    }

    private suspend fun transfer(
        from: Long,
        to: Long,
    ): CashBookDto.TransferResponseDto {
        val belegDatum =
            currentTimeStamp().date.let {
                "${it.dayOfMonth.toString().padStart(2, '0')}.${it.monthNumber.toString().padStart(2, '0')}.${it.year}"
            }
        return GlobalContext.get().get<CashBookTransferService>().createTransfer(
            employeeId = admin(),
            deviceId = deviceId,
            request = CashBookDto.CreateTransferRequestDto(fromBookId = from, toBookId = to, amount = "5.00", belegDatum = belegDatum),
        )
    }

    private fun kassenbuch(): KassenbuchService = GlobalContext.get().get()

    private fun admin(): String =
        db.seed
            .employeeByUsername("admin")
            .id
            .toString()

    private fun entry(
        type: KassenbuchEntryType,
        amount: String,
        cashBookId: Long?,
        documentId: Long? = null,
    ) = KassenbuchDto.CreateKassenbuchEntryRequestDto(
        entryType = type,
        lines = listOf(KassenbuchDto.EntryLineDto(vatRate = "19", amount = amount)),
        belegtext = "CLL ${type.name}",
        documentId = documentId,
        cashBookId = cashBookId,
    )

    /** Books [type] of [amount] through the operator path; returns the header id. */
    private suspend fun book(
        type: KassenbuchEntryType,
        amount: String,
        cashBookId: Long?,
    ): Long =
        kassenbuch()
            .createEntry(admin(), deviceId, entry(type, amount, cashBookId, newDocument()))
            .entries
            .single()
            .id

    private var docCounter = 0

    private fun newDocument(): Long {
        val filename = "cll-${++docCounter}.pdf"
        return db.seed.documentRow(filename, "/tmp/test/cll-$docCounter.pdf", "cll-hash-$docCounter", db.seed.employeeByUsername("admin").id)
    }

    /** The test engine with a [WriteLock] that records every key it is asked for before delegating. */
    private class RecordingEngine(
        private val delegate: DatabaseEngine,
        private val keys: MutableList<Long>,
    ) : DatabaseEngine by delegate {
        override val writeLock: WriteLock =
            object : WriteLock {
                override fun lock(key: LockKey) {
                    keys += key.id
                    delegate.writeLock.lock(key)
                }

                override suspend fun <T> withSessionLock(
                    key: LockKey,
                    block: suspend () -> T,
                ): T {
                    keys += key.id
                    return delegate.writeLock.withSessionLock(key, block)
                }
            }
    }

    private companion object {
        const val RETIRED_LOCK_ID = 1L
    }
}
