package org.example.project.features.cardTerminal

import io.ktor.http.HttpStatusCode
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.example.project.core.error.PosErrorCode
import org.example.project.db.DatabaseEngine
import org.example.project.db.EcrTestEngines
import org.example.project.db.EcrTestSeeds
import org.example.project.db.testing.SqliteTestFile
import org.example.project.features.cardTerminal.data.repository.CardTerminalRepositoryImpl
import org.example.project.features.cardTerminal.data.repository.CardTransactionRepositoryImpl
import org.example.project.features.cardTerminal.data.service.CardPaymentServiceImpl
import org.example.project.features.cardTerminal.data.service.CardTerminalServiceImpl
import org.example.project.features.cardTerminal.zvt.client.ZvtMessageHandler
import org.example.project.features.cardTerminal.zvt.models.ZvtTransactionResult
import org.example.project.features.employee.domain.repository.EmployeeRepository
import org.example.project.features.setup.domain.repository.ShopInfoRepository
import org.example.project.infrastructure.errors.PosException
import org.example.project.utils.TestOnlyApi
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import java.lang.reflect.Proxy
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * Review Focus 2 (slice-2 Decision 11): two cashiers, one card terminal. The real [CardTerminalServiceImpl] and
 * [CardPaymentServiceImpl] run on a SQLite engine against a [GatedZvtClient] that holds the first authorization at
 * the device; a second authorization started meanwhile must be refused with 409 `CARD_TERMINAL_BUSY` without reaching
 * the device, and every way out of a claimed authorization must leave `is_busy` false.
 */
@OptIn(TestOnlyApi::class)
class CardPaymentBusyClaimTest {
    private lateinit var file: SqliteTestFile
    private lateinit var engine: DatabaseEngine
    private lateinit var terminals: CardTerminalRepositoryImpl
    private lateinit var transactions: CardTransactionRepositoryImpl
    private lateinit var device: GatedZvtClient
    private lateinit var payments: CardPaymentServiceImpl
    private lateinit var terminalService: CardTerminalServiceImpl
    private var terminalId = 0L

    @BeforeEach
    fun setUp() {
        file = SqliteTestFile()
        engine = EcrTestEngines.sqlite(file)
        terminals = CardTerminalRepositoryImpl(engine)
        transactions = CardTransactionRepositoryImpl(engine)
        terminalId = write { EcrTestSeeds.cardTerminal(engine.driver, EcrTestSeeds.shop(engine.driver)) }
        terminalService = CardTerminalServiceImpl(terminals, unusedProxy<ShopInfoRepository>(), engine.transactor)
        device = GatedZvtClient()
        terminalService.attachClient(terminalId, device, ZvtMessageHandler())
        payments = CardPaymentServiceImpl(terminalService, terminals, transactions, unusedProxy<EmployeeRepository>(), engine.transactor)
    }

    @AfterEach
    fun tearDown() {
        engine.close()
        file.close()
    }

    private fun <T> write(block: () -> T): T = runBlocking { engine.transactor.run(write = true, block = block) }

    private fun isBusy(): Boolean = checkNotNull(write { terminals.getById(terminalId) }).isBusy

    private fun rows() = write { transactions.listByTerminalSince(terminalId, null) }

    @Test
    fun `a second concurrent authorization gets 409 without reaching the device, and the terminal ends idle`() =
        runBlocking {
            val approved = ZvtTransactionResult(approved = true, resultCode = 0, errorDescription = "", amountCents = 1690)
            val first = async(Dispatchers.Default) { payments.authorizePayment(terminalId, 1690, "eur") }
            try {
                withTimeout(10_000) { device.entered.await() }
                assertTrue(isBusy(), "the first authorization holds the terminal while it waits at the device")

                // Bounded: a second authorization that reached the device would wait there and fail by timeout.
                val refused = assertFailsWith<PosException> { withTimeout(10_000) { payments.authorizePayment(terminalId, 500, "EUR") } }
                assertEquals(PosErrorCode.CARD_TERMINAL_BUSY, refused.code)
                assertEquals(HttpStatusCode.Conflict, refused.httpStatus)
                assertEquals(1, device.authorizeCalls.get(), "only the first authorization reached the device")
                assertTrue(isBusy(), "the refused claim must not release the first one's terminal")
            } finally {
                device.outcome.complete(approved)
            }
            val recorded = withTimeout(10_000) { first.await() }

            assertEquals(1690, recorded.amountCents)
            assertEquals("EUR", recorded.currency)
            assertFalse(isBusy())
            assertEquals(listOf(recorded.id), rows().map { it.id })
        }

    @Test
    fun `an authorization cancelled at the device (client gone) releases the terminal for the next one`() =
        runBlocking {
            val abandoned = async(Dispatchers.Default) { payments.authorizePayment(terminalId, 1690, "EUR") }
            withTimeout(10_000) { device.entered.await() }
            assertTrue(isBusy())

            abandoned.cancelAndJoin()

            assertFalse(isBusy(), "a cancelled authorization must not leave the terminal busy")
            assertEquals(0, rows().size)

            val next = GatedZvtClient()
            next.outcome.complete(ZvtTransactionResult(approved = true, resultCode = 0, errorDescription = "", amountCents = 500))
            terminalService.attachClient(terminalId, next, ZvtMessageHandler())
            val recorded = withTimeout(10_000) { payments.authorizePayment(terminalId, 500, "EUR") }

            assertEquals(500, recorded.amountCents)
            assertFalse(isBusy())
        }

    @Test
    fun `an approval the caller is cancelled right after is still recorded, and the terminal ends idle`() =
        runBlocking {
            val charged = GatedZvtClient(cancelCallerOnReturn = true)
            charged.outcome.complete(
                ZvtTransactionResult(approved = true, resultCode = 0, errorDescription = "", amountCents = 1690, traceNumber = 77),
            )
            terminalService.attachClient(terminalId, charged, ZvtMessageHandler())

            val call = async(Dispatchers.Default) { payments.authorizePayment(terminalId, 1690, "EUR") }
            withTimeout(10_000) { call.join() }

            assertTrue(call.isCancelled, "the caller was cancelled after the terminal approved")
            val recorded = rows()
            assertEquals(1, recorded.size, "the approved charge must have its card_transaction row")
            assertEquals(1690, recorded.single().amountCents)
            assertEquals("77", recorded.single().traceNumber)
            assertEquals(0, recorded.single().resultCode)
            assertFalse(isBusy())
        }

    @Test
    fun `a declined authorization leaves the terminal idle and records nothing`() =
        runBlocking {
            device.outcome.complete(ZvtTransactionResult(approved = false, resultCode = 5, errorDescription = "declined by issuer"))

            val declined = assertFailsWith<PosException> { payments.authorizePayment(terminalId, 1690, "EUR") }

            assertEquals(PosErrorCode.CARD_TRANSACTION_DECLINED, declined.code)
            assertFalse(isBusy())
            assertEquals(0, rows().size)
        }

    @Test
    fun `a device failure leaves the terminal idle and records nothing`() =
        runBlocking {
            device.outcome.completeExceptionally(java.io.IOException("connection reset"))

            val failed = assertFailsWith<PosException> { payments.authorizePayment(terminalId, 1690, "EUR") }

            assertEquals(PosErrorCode.CARD_TERMINAL_UNREACHABLE, failed.code)
            assertFalse(isBusy())
            assertEquals(0, rows().size)
        }

    private inline fun <reified T : Any> unusedProxy(): T =
        Proxy.newProxyInstance(T::class.java.classLoader, arrayOf(T::class.java)) { _, method, _ ->
            error("${T::class.simpleName}.${method.name} is not used by this test")
        } as T
}
