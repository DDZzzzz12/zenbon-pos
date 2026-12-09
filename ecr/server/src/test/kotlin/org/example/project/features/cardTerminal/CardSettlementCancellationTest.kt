package org.example.project.features.cardTerminal

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.example.project.db.DatabaseEngine
import org.example.project.db.EcrTestEngines
import org.example.project.db.EcrTestSeeds
import org.example.project.db.testing.SqliteTestFile
import org.example.project.features.cardTerminal.data.repository.CardSettlementRepositoryImpl
import org.example.project.features.cardTerminal.data.repository.CardTerminalRepositoryImpl
import org.example.project.features.cardTerminal.data.repository.CardTransactionRepositoryImpl
import org.example.project.features.cardTerminal.data.service.CardSettlementServiceImpl
import org.example.project.features.cardTerminal.data.service.CardTerminalServiceImpl
import org.example.project.features.cardTerminal.zvt.client.ZvtMessageHandler
import org.example.project.features.cardTerminal.zvt.models.ZvtTransactionResult
import org.example.project.features.setup.domain.repository.ShopInfoRepository
import org.example.project.utils.TestOnlyApi
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import java.lang.reflect.Proxy
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * The terminal has closed its day (end of day answered) and the caller is cancelled before the settlement is stored: the
 * settlement and its detail rows must still be written, in one transaction.
 */
@OptIn(TestOnlyApi::class)
class CardSettlementCancellationTest {
    private lateinit var file: SqliteTestFile
    private lateinit var engine: DatabaseEngine
    private lateinit var settlements: CardSettlementRepositoryImpl
    private lateinit var service: CardSettlementServiceImpl
    private lateinit var terminalService: CardTerminalServiceImpl
    private var terminalId = 0L

    @BeforeEach
    fun setUp() {
        file = SqliteTestFile()
        engine = EcrTestEngines.sqlite(file)
        val terminals = CardTerminalRepositoryImpl(engine)
        settlements = CardSettlementRepositoryImpl(engine)
        terminalId = write { EcrTestSeeds.cardTerminal(engine.driver, EcrTestSeeds.shop(engine.driver)) }
        terminalService =
            CardTerminalServiceImpl(
                terminals,
                Proxy.newProxyInstance(ShopInfoRepository::class.java.classLoader, arrayOf(ShopInfoRepository::class.java)) { _, m, _ ->
                    error("ShopInfoRepository.${m.name} is not used by this test")
                } as ShopInfoRepository,
                engine.transactor,
            )
        service =
            CardSettlementServiceImpl(
                terminalService,
                terminals,
                CardTransactionRepositoryImpl(engine),
                settlements,
                engine.transactor,
            )
    }

    @AfterEach
    fun tearDown() {
        engine.close()
        file.close()
    }

    private fun <T> write(block: () -> T): T = runBlocking { engine.transactor.run(write = true, block = block) }

    private fun count(table: String): Long =
        write {
            engine.driver
                .executeQuery(null, "SELECT COUNT(*) FROM $table", { c ->
                    c.next()
                    app.cash.sqldelight.db.QueryResult
                        .Value(checkNotNull(c.getLong(0)))
                }, 0)
                .value
        }

    @Test
    fun `a settlement the caller is cancelled right after end-of-day for is still stored with its details`() =
        runBlocking {
            val closed =
                GatedZvtClient(
                    cancelCallerOnReturn = true,
                    endOfDayResult =
                        ZvtTransactionResult(
                            approved = true,
                            resultCode = 0,
                            errorDescription = "",
                            amountCents = 1690,
                            cardType = 5,
                            cardTypeName = "girocard",
                        ),
                )
            terminalService.attachClient(terminalId, closed, ZvtMessageHandler())

            val call = async(Dispatchers.Default) { service.executeSettlement(terminalId, null) }
            withTimeout(10_000) { call.join() }

            assertTrue(call.isCancelled, "the caller was cancelled after the terminal closed its day")
            assertEquals(1, count("card_settlement"), "the closed day must have its card_settlement row")
            assertEquals(1, count("card_settlement_detail"))
        }
}
