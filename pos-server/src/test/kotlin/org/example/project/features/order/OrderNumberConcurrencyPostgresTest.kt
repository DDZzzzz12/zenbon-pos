package org.example.project.features.order

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.example.project.db.Isolation
import org.example.project.features.order.data.service.OrderNumberAllocator
import org.example.project.features.order.domain.repository.OrderRepository
import org.example.project.features.table.domain.repository.TableSessionRepository
import org.example.project.testutils.seed.TestDbScope
import org.example.project.testutils.seed.fiscalTerminal
import org.example.project.utils.errorHandling.RetryConfig
import org.example.project.utils.errorHandling.withRetryThrows
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals

/**
 * Parallel orders from several tills must get distinct, contiguous numbers (`POST /api/orders`
 * answered 500 on a duplicate `ORD-20261008-7` once in ~14k orders under a 3-cashier stress loop),
 * starting from an EMPTY counter, so the first-ever orders race on seeding it too.
 *
 * Postgres only, on purpose: H2 ran the default suite on one connection and never contended, so a
 * counter without its row lock — or the old `max(id) + 1` — passed there. Each writer reproduces the
 * shape of `OrderServiceImpl.createOrder`: `OrderNumberAllocator.ensureSeeded` before the transaction,
 * then a REPEATABLE_READ transaction that has already READ (its snapshot is fixed before the number is
 * drawn, which is what made the old maximum stale), draws the number and inserts the order (`OrderRepository.insert`),
 * holds the transaction open a moment and commits under the `t_order_order_number_unique` constraint —
 * wrapped in the same `withRetryThrows(AGGRESSIVE)` the service uses.
 *
 * On TestDb (step 5 S4e): was `postgresTest` over an Exposed-created schema and Exposed's `dbQuery`; now the
 * fresh-install baseline and REPEATABLE READ transactions of the native engine's transactor.
 */
@Tag("testdb")
@DisplayName("Concurrent order creation yields distinct, contiguous order numbers on PostgreSQL")
class OrderNumberConcurrencyPostgresTest {
    private lateinit var db: TestDbScope
    private lateinit var repo: OrderRepository
    private lateinit var numbers: OrderNumberAllocator
    private var sessionId = 0L
    private var terminalId = 0L

    @BeforeEach
    fun startDatabase() {
        db = TestDbScope.open()
        repo = db.seed.repository()
        numbers = db.seed.repository()
        sessionId = db.seed.tableWithSession("PAR1").sessionId
        db.seed.fiscalTerminal("par-device", "TERM-PAR")
        terminalId = db.sql.long("SELECT id FROM terminals WHERE device_id = 'par-device'")
    }

    @AfterEach
    fun tearDown() = db.close()

    @Test
    fun `parallel cashiers creating orders never draw the same number`() {
        val cashiers = 3
        val ordersEach = 15
        val start = CompletableDeferred<Unit>()
        val sessions = db.seed.repository<TableSessionRepository>()
        assertEquals(0L, db.sql.long("SELECT count(*) FROM order_number_sequence"), "the counter starts empty")

        val issued =
            runBlocking {
                val calls =
                    (1..cashiers).map { cashier ->
                        async(Dispatchers.IO) {
                            start.await()
                            List(ordersEach) { n ->
                                withRetryThrows("parallel order $cashier/$n", RetryConfig.AGGRESSIVE) {
                                    numbers.ensureSeeded()
                                    db.engine.transactor.run(write = true, isolation = Isolation.REPEATABLE_READ) {
                                        // Fix the snapshot BEFORE the number is drawn, as createOrder does.
                                        repo.bySessions(listOf(sessionId))
                                        val owner = checkNotNull(sessions.findById(sessionId)).employeeId
                                        val orderNumber = numbers.next()
                                        repo.insert(orderNumber, owner, sessionId, isTraining = false, terminalId = terminalId)
                                        Thread.sleep(10) // keep the counter row locked while others queue
                                        orderNumber
                                    }
                                }
                            }
                        }
                    }
                start.complete(Unit)
                withTimeout(120_000) { calls.awaitAll() }.flatten()
            }

        val total = cashiers * ordersEach
        val drawn = issued.map { it.substringAfterLast('-').toLong() }.sorted()
        assertEquals(total, issued.toSet().size, "every order number must be unique: ${issued.sorted()}")
        assertEquals(
            (1L..total).toList(),
            drawn,
            "the numbers must be contiguous from the empty counter's first — a committed order never loses its number",
        )
        val stored = db.sql.strings("SELECT order_number FROM t_order").toSet()
        assertEquals(issued.toSet(), stored, "every issued number belongs to a committed order")
    }
}
