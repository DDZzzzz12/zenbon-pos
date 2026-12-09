package org.example.project.features.order

import app.cash.sqldelight.db.QueryResult
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.runBlocking
import org.example.project.db.DatabaseEngine
import org.example.project.db.EcrTestSeeds
import org.example.project.db.Isolation
import org.example.project.features.order.data.repository.OrderNumberSequenceRepositoryImpl
import org.example.project.features.order.data.service.OrderNumberAllocator
import org.example.project.features.order.domain.repository.OrderNumberSequenceRepository
import org.example.project.utils.errorHandling.RetryConfig
import org.example.project.utils.errorHandling.withRetryThrows
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import java.time.LocalDate
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull

/**
 * Behaviour [OrderNumberAllocator] must show on every engine: the first issuance seeds past every issued number
 * and order id, a rolled-back issuance returns its number, an unseeded counter refuses, and concurrent issuances
 * and first-ever seeders do not collide.
 *
 * The two concurrency cases only exercise a lock where writers overlap ([writersOverlap]): on PostgreSQL both
 * transactions are open at once and meet on the counter row or on `EcrLocks.ORDER_NUMBER_SEED`. SQLite opens a
 * write transaction with `BEGIN IMMEDIATE`, so the second writer waits for the first to commit before it reads
 * anything; there the cases only show the serialised result. A plain-`SELECT` mutant (reading `next_value` before
 * taking the row lock, or seeding without the lock) fails the PostgreSQL leg only.
 */
abstract class OrderNumberAllocatorContract {
    abstract fun newEngine(): DatabaseEngine

    /** Cleanup that must run once the engine is closed (deleting a database file). */
    protected open fun afterEngineClosed() = Unit

    /** True when two write transactions of this engine can be open at once (PostgreSQL), false when they serialise (SQLite). */
    protected abstract val writersOverlap: Boolean

    protected lateinit var engine: DatabaseEngine
    private lateinit var sequence: OrderNumberSequenceRepositoryImpl
    private val today = LocalDate.of(2026, 11, 8)

    @BeforeEach
    fun setUpContract() {
        engine = newEngine()
        sequence = OrderNumberSequenceRepositoryImpl(engine)
    }

    @AfterEach
    fun closeEngine() {
        engine.close()
        afterEngineClosed()
    }

    private fun <T> write(block: () -> T): T = runBlocking { engine.transactor.run(write = true, block = block) }

    private fun allocator(numbers: OrderNumberSequenceRepository = sequence) = OrderNumberAllocator(numbers, engine) { today }

    /** Seven orders, ids 1–7, one of them numbered `ORD-20260101-41`; the others carry no `ORD-` number. */
    private fun sevenOrdersOneNumbered41() =
        write {
            val driver = engine.driver
            val employee = EcrTestSeeds.employee(driver, UUID.randomUUID())
            val session = EcrTestSeeds.tableSession(driver, EcrTestSeeds.rTable(driver, EcrTestSeeds.locationType(driver)), employee)
            repeat(3) { EcrTestSeeds.order(driver, session, employee) }
            EcrTestSeeds.order(driver, session, employee, orderNumber = "ORD-20260101-41")
            repeat(3) { EcrTestSeeds.order(driver, session, employee) }
        }

    @Test
    fun `the first issuance seeds past every issued number and order id`() {
        sevenOrdersOneNumbered41()
        assertEquals(7, write { sequence.maxOrderId() })
        assertEquals(41, write { sequence.highestIssued("ORD") })
        val numbers = allocator()

        runBlocking { numbers.ensureSeeded() }

        assertEquals("ORD-20261108-42", write { numbers.next() })
        assertEquals("ORD-20261108-43", write { numbers.next() })
        runBlocking { numbers.ensureSeeded() }
        assertEquals("ORD-20261108-44", write { numbers.next() }, "a seeded counter is left alone")
    }

    @Test
    fun `an install whose orders carry no ORD number continues past the highest order id`() {
        write {
            val driver = engine.driver
            val employee = EcrTestSeeds.employee(driver, UUID.randomUUID())
            val session = EcrTestSeeds.tableSession(driver, EcrTestSeeds.rTable(driver, EcrTestSeeds.locationType(driver)), employee)
            repeat(3) { EcrTestSeeds.order(driver, session, employee) }
        }
        val numbers = allocator()

        runBlocking { numbers.ensureSeeded() }

        assertEquals("ORD-20261108-4", write { numbers.next() })
    }

    @Test
    fun `a rolled-back issuance returns its number`() {
        val numbers = allocator()
        runBlocking { numbers.ensureSeeded() }
        assertEquals("ORD-20261108-1", write { numbers.next() })

        assertFailsWith<IllegalStateException> {
            write {
                numbers.next()
                error("order write failed after the number was drawn")
            }
        }

        assertEquals("ORD-20261108-2", write { numbers.next() }, "the failed order's number is issued again")
    }

    @Test
    fun `next without a seed throws`() {
        val failure = assertFailsWith<IllegalStateException> { write { allocator().next() } }

        assertEquals("order_number_sequence not seeded", failure.message)
        assertNull(write { sequence.find("ORD") }, "next creates no row")
    }

    @Test
    fun `two transactions issuing at once get consecutive numbers`() = issuingAtOnce(Isolation.REPEATABLE_READ)

    /**
     * The isolation `createOrder` runs at when the table-session voucher sale opens the transaction it joins. Here a
     * waiter re-reads the row after the winner commits instead of failing; reading `next_value` before the row
     * lock (the plain-`SELECT` mutant) hands out the winner's number a second time.
     */
    @Test
    fun `two read-committed transactions issuing at once get consecutive numbers`() = issuingAtOnce(Isolation.READ_COMMITTED)

    /**
     * Two writers each read a row first (on PostgreSQL REPEATABLE_READ that fixes the snapshot before the number is
     * drawn, as `createOrder` does), meet behind a latch where writers overlap, then draw; the first to take the row
     * lock holds it for 200 ms before committing, so the other is still waiting on it. Each runs inside the
     * `withRetryThrows(AGGRESSIVE)` `createOrder` uses.
     */
    private fun issuingAtOnce(isolation: Isolation) {
        val numbers = allocator()
        runBlocking { numbers.ensureSeeded() }
        val bothRead = CountDownLatch(2)
        val metBehindLatch = AtomicInteger()
        val attempts = AtomicInteger()

        val issued =
            runBlocking {
                (1..2)
                    .map { writer ->
                        async(Dispatchers.IO) {
                            var attempt = 0
                            withRetryThrows("issuer $writer", RetryConfig.AGGRESSIVE) {
                                attempt++
                                attempts.incrementAndGet()
                                engine.transactor.run(write = true, isolation = isolation) {
                                    sequence.find("ORD")
                                    if (writersOverlap && attempt == 1) {
                                        bothRead.countDown()
                                        if (bothRead.await(LATCH_SECONDS, TimeUnit.SECONDS)) metBehindLatch.incrementAndGet()
                                    }
                                    val number = numbers.next()
                                    Thread.sleep(HOLD_MS) // hold the row lock while the other writer queues on it
                                    number
                                }
                            }
                        }
                    }.awaitAll()
            }

        if (writersOverlap) assertEquals(2, metBehindLatch.get(), "both writers must have read before either drew a number")
        assertEquals(setOf("ORD-20261108-1", "ORD-20261108-2"), issued.toSet(), "attempts: ${attempts.get()}")
        assertEquals("ORD-20261108-3", write { numbers.next() }, "both increments committed")
    }

    @Test
    fun `two first-ever seeders insert one row`() {
        sevenOrdersOneNumbered41()
        val bothFoundNoRow = CountDownLatch(2)
        val metBehindLatch = AtomicInteger()
        val firstReads = AtomicInteger()
        // The first lookup of each seeder waits for the other's: both see the empty table before either inserts.
        val gated =
            object : OrderNumberSequenceRepository by sequence {
                override fun find(prefix: String): Long? {
                    val found = sequence.find(prefix)
                    if (writersOverlap && firstReads.incrementAndGet() <= 2) {
                        bothFoundNoRow.countDown()
                        if (bothFoundNoRow.await(LATCH_SECONDS, TimeUnit.SECONDS)) metBehindLatch.incrementAndGet()
                    }
                    return found
                }
            }
        val numbers = allocator(gated)

        runBlocking { List(2) { async(Dispatchers.IO) { numbers.ensureSeeded() } }.awaitAll() }

        if (writersOverlap) assertEquals(2, metBehindLatch.get(), "both seeders must have found no row before either inserted")
        assertEquals(1L, write { countRows() }, "exactly one counter row")
        assertEquals("ORD-20261108-42", write { allocator().next() })
    }

    /**
     * The race as it runs where `EcrLocks.ORDER_NUMBER_SEED` locks nothing: both seeders find no row, inside
     * the lock as well as before it, and both insert. The wrapper hides the row from the four seeding reads (each
     * seeder's check before and after the lock), so the loser's insert fails on the unique index on every engine
     * — after the winner committed (PostgreSQL waits on the lock, SQLite on the writer) — and only the loser's
     * re-check after the violation reads the table as it is.
     */
    @Test
    fun `two seeders on an empty table both complete when the seed lock does not separate them`() {
        val bothStarted = CountDownLatch(2)
        val metBehindLatch = AtomicInteger()
        val reads = AtomicInteger()
        val lockBlind =
            object : OrderNumberSequenceRepository by sequence {
                override fun find(prefix: String): Long? {
                    val read = reads.incrementAndGet()
                    if (writersOverlap && read <= 2) {
                        bothStarted.countDown()
                        if (bothStarted.await(LATCH_SECONDS, TimeUnit.SECONDS)) metBehindLatch.incrementAndGet()
                    }
                    return if (read <= SEEDING_READS) null else sequence.find(prefix)
                }
            }
        val numbers = allocator(lockBlind)

        runBlocking { List(2) { async(Dispatchers.IO) { numbers.ensureSeeded() } }.awaitAll() }

        if (writersOverlap) assertEquals(2, metBehindLatch.get(), "both seeders must have started before either inserted")
        assertEquals(SEEDING_READS + 1, reads.get(), "the loser re-checked once after its insert failed")
        assertEquals(1L, write { countRows() }, "exactly one counter row")
        assertEquals("ORD-20261108-1", write { allocator().next() })
    }

    private fun countRows(): Long =
        engine.driver
            .executeQuery(
                null,
                "SELECT COUNT(*) FROM order_number_sequence",
                { cursor ->
                    cursor.next()
                    QueryResult.Value(cursor.getLong(0) ?: 0L)
                },
                0,
            ).value

    private companion object {
        const val LATCH_SECONDS = 10L
        const val HOLD_MS = 200L

        /** Two seeders, each reading the row before and after taking the seed lock. */
        const val SEEDING_READS = 4
    }
}
