package org.example.project.features.order

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.runBlocking
import org.example.project.features.order.data.repository.OrderNumberSequenceRepositoryImpl
import org.example.project.features.order.data.service.OrderNumberAllocator
import org.example.project.features.order.domain.repository.OrderNumberSequenceRepository
import org.example.project.features.order.domain.repository.OrderRepository
import org.example.project.testutils.seed.SeededSession
import org.example.project.testutils.seed.TestDbScope
import org.example.project.testutils.seed.terminal
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import java.time.LocalDate
import java.time.format.DateTimeFormatter
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

/**
 * The counter behind `order_number` (duplicate `ORD-20261008-7` under parallel `POST /api/orders`), through
 * [OrderNumberAllocator] on the TestDb engine, seeded before the transaction and drawn inside it, as `createOrder`
 * does. Sequential semantics, plus two first-ever seeders at once. The issuance concurrency lives in
 * `OrderNumberConcurrencyPostgresTest` and the allocator's contract.
 *
 * On TestDb (step 5 S4e) the seed lock `EcrLocks.ORDER_NUMBER_SEED` is a real advisory lock, so the H2 race (both
 * seeders insert, the loser's unique violation is swallowed) cannot happen; the race test now proves the Postgres
 * shape of the same promise: both seeders miss the row before the lock, the lock serialises them, and the second one
 * finds the first one's row (or, under a snapshot that predates it, hits the unique key and is caught) — one row,
 * both complete.
 */
@Tag("testdb")
@DisplayName("Order numbers come from a locked counter")
class OrderNumberSequenceTest {
    private lateinit var db: TestDbScope
    private lateinit var numbers: OrderNumberAllocator

    private val today: String
        get() = LocalDate.now().format(DateTimeFormatter.ofPattern("yyyyMMdd"))

    private lateinit var session: SeededSession

    @BeforeEach
    fun setUp() {
        db = TestDbScope.open()
        numbers = db.seed.repository<OrderNumberAllocator>()
        session = db.seed.tableWithSession("SEQ1")
    }

    @AfterEach
    fun tearDown() = db.close()

    private fun issue(): String =
        runBlocking {
            numbers.ensureSeeded()
            db.engine.transactor.run(write = true) { numbers.next() }
        }

    @Test
    fun `numbers keep the visible format and count up by one`() {
        val first = issue()
        assertTrue(Regex("ORD-$today-\\d+").matches(first), "visible format is unchanged: $first")
        val n = first.substringAfterLast('-').toLong()
        assertEquals(listOf("ORD-$today-${n + 1}", "ORD-$today-${n + 2}"), List(2) { issue() })
    }

    @Test
    fun `an install without a counter row continues past the highest number already issued`() {
        // One order numbered 41 under an older date. max(id) + 1 would answer 2 — a number that
        // may already exist; the counter must start past every issued number.
        val terminalId = db.seed.terminal("seq-device", "TERM-SEQ")
        val owner = db.sql.string("SELECT employee_id FROM table_session WHERE table_session_id = ?", session.sessionId)!!
        db.seed.write {
            db.seed.repository<OrderRepository>().insert("ORD-20200101-41", java.util.UUID.fromString(owner), session.sessionId, false, terminalId)
        }

        assertEquals("ORD-$today-42", issue())
        assertEquals("ORD-$today-43", issue())
    }

    /**
     * Both seeders read the empty table before the seed lock, released together by a latch, so both go for the lock;
     * the lock serialises them and the second must neither fail nor write a second row.
     */
    @Test
    fun `two first-ever seeders at once both complete with one counter row`() {
        val beforeLock = CountDownLatch(2)
        val reads = AtomicInteger()
        val sequence = OrderNumberSequenceRepositoryImpl(db.engine)
        val gated =
            object : OrderNumberSequenceRepository by sequence {
                override fun find(prefix: String): Long? {
                    val found = sequence.find(prefix)
                    if (reads.incrementAndGet() <= 2) {
                        beforeLock.countDown()
                        assertTrue(beforeLock.await(LATCH_SECONDS, TimeUnit.SECONDS), "the other seeder never read")
                    }
                    return found
                }
            }
        val racing = OrderNumberAllocator(gated, db.engine)

        runBlocking { List(2) { async(Dispatchers.IO) { racing.ensureSeeded() } }.awaitAll() }

        assertEquals(1L, db.sql.long("SELECT count(*) FROM order_number_sequence"), "exactly one counter row")
        assertTrue(Regex("ORD-$today-\\d+").matches(issue()), "the seeded counter issues")
    }

    @Test
    fun `a rolled-back issuance hands its number to the next order`() {
        val first = issue()
        val n = first.substringAfterLast('-').toLong()
        assertFailsWith<IllegalStateException> {
            runBlocking {
                db.engine.transactor.run(write = true) {
                    numbers.next()
                    error("order write failed after the number was drawn")
                }
            }
        }
        assertEquals("ORD-$today-${n + 1}", issue(), "the failed order's number is reissued")
        Unit
    }

    private companion object {
        const val LATCH_SECONDS = 10L
    }
}
