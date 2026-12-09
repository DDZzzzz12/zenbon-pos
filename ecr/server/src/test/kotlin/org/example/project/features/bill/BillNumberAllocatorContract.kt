package org.example.project.features.bill

import app.cash.sqldelight.db.QueryResult
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.runBlocking
import kotlinx.datetime.LocalDateTime
import org.example.project.db.DatabaseEngine
import org.example.project.db.EcrTestSeeds
import org.example.project.db.Isolation
import org.example.project.features.bill.data.repository.BillNumberSequenceRepositoryImpl
import org.example.project.features.bill.data.service.BillNumberAllocator
import org.example.project.features.bill.data.service.BillWriteConflict
import org.example.project.features.bill.domain.repository.BillNumberSequenceRepository
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

/**
 * Behaviour [BillNumberAllocator] must show on every engine: a month's first issuance continues past every number
 * issued that month, a month without bills starts at 0, a rolled-back issuance returns its number, an unseeded month
 * seeds inline, and concurrent issuances and first-of-month seeders do not collide.
 *
 * The two concurrency cases only exercise a lock where writers overlap ([writersOverlap]): on PostgreSQL both
 * transactions are open at once and meet on the month row or on `EcrLocks.BILL_NUMBER_SEED`. SQLite opens a write
 * transaction with `BEGIN IMMEDIATE`, so the second writer waits for the first to commit before it reads anything;
 * there the cases only show the serialised result. A plain-`SELECT` mutant (reading `next_value` before taking the
 * row lock, or seeding without the lock) fails the PostgreSQL leg only.
 */
abstract class BillNumberAllocatorContract {
    abstract fun newEngine(): DatabaseEngine

    /** Cleanup that must run once the engine is closed (deleting a database file). */
    protected open fun afterEngineClosed() = Unit

    /** True when two write transactions of this engine can be open at once (PostgreSQL), false when they serialise (SQLite). */
    protected abstract val writersOverlap: Boolean

    protected lateinit var engine: DatabaseEngine
    private lateinit var sequence: BillNumberSequenceRepositoryImpl

    @Volatile
    private var clock = LocalDateTime(2026, 11, 3, 10, 0)

    @BeforeEach
    fun setUpContract() {
        engine = newEngine()
        sequence = BillNumberSequenceRepositoryImpl(engine)
    }

    @AfterEach
    fun closeEngine() {
        engine.close()
        afterEngineClosed()
    }

    private fun <T> write(block: () -> T): T = runBlocking { engine.transactor.run(write = true, block = block) }

    private fun allocator(numbers: BillNumberSequenceRepository = sequence) = BillNumberAllocator(numbers, engine) { clock }

    /** Bills numbered [numbers] on one session. */
    private fun billsNumbered(vararg numbers: String) =
        write {
            val driver = engine.driver
            val employee = EcrTestSeeds.employee(driver, UUID.randomUUID())
            val session = EcrTestSeeds.tableSession(driver, EcrTestSeeds.rTable(driver, EcrTestSeeds.locationType(driver)), employee)
            numbers.forEach { EcrTestSeeds.bill(driver, session, employee, number = it) }
        }

    @Test
    fun `the month's first issuance continues past every number issued that month`() {
        billsNumbered("RE-261103-41", "RE-261001-90")
        assertEquals(41, write { sequence.highestIssued("RE-2611") })
        val numbers = allocator()

        runBlocking { numbers.ensureSeeded() }

        assertEquals("RE-261103-42", write { numbers.next() }, "October's 90 does not count in November")
        assertEquals("RE-261103-43", write { numbers.next() })
        runBlocking { numbers.ensureSeeded() }
        assertEquals("RE-261103-44", write { numbers.next() }, "a seeded month is left alone")
    }

    @Test
    fun `a month without bills starts at 0`() {
        val numbers = allocator()
        runBlocking { numbers.ensureSeeded() }

        assertEquals(listOf("RE-261103-0", "RE-261103-1", "RE-261103-2"), List(3) { write { numbers.next() } })
    }

    @Test
    fun `a rolled-back issuance returns its number`() {
        val numbers = allocator()
        runBlocking { numbers.ensureSeeded() }
        assertEquals("RE-261103-0", write { numbers.next() })

        assertFailsWith<IllegalStateException> {
            write {
                numbers.next()
                error("bill write failed after the number was drawn")
            }
        }

        assertEquals("RE-261103-1", write { numbers.next() }, "the failed bill's number is issued again")
    }

    @Test
    fun `next without a seed seeds inline`() {
        billsNumbered("RE-261102-41")

        assertEquals("RE-261103-42", write { allocator().next() })
        assertEquals(43L, write { sequence.find("2611") }, "the inline seed created the month's row")
        assertEquals(1L, write { countRows() })
    }

    @Test
    fun `two transactions issuing at once get consecutive numbers`() = issuingAtOnce(Isolation.REPEATABLE_READ)

    /**
     * Here a waiter re-reads the row after the winner commits instead of failing; reading `next_value` before the row
     * lock (the plain-`SELECT` mutant) hands out the winner's number a second time.
     */
    @Test
    fun `two read-committed transactions issuing at once get consecutive numbers`() = issuingAtOnce(Isolation.READ_COMMITTED)

    /**
     * Two writers each read a row first (on PostgreSQL REPEATABLE_READ that fixes the snapshot before the number is
     * drawn, as `createBill` does), meet behind a latch where writers overlap, then draw; the first to take the row
     * lock holds it for 200 ms before committing, so the other is still waiting on it. Each runs inside the
     * [BillWriteConflict.retrying] the bill writes use.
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
                            BillWriteConflict.retrying("issuer $writer") {
                                attempt++
                                attempts.incrementAndGet()
                                engine.transactor.run(write = true, isolation = isolation) {
                                    sequence.find("2611")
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
        assertEquals(setOf("RE-261103-0", "RE-261103-1"), issued.toSet(), "attempts: ${attempts.get()}")
        assertEquals("RE-261103-2", write { numbers.next() }, "both increments committed")
    }

    @Test
    fun `two first-of-month seeders insert one row`() {
        billsNumbered("RE-261101-41")
        val bothFoundNoRow = CountDownLatch(2)
        val metBehindLatch = AtomicInteger()
        val firstReads = AtomicInteger()
        // The first lookup of each seeder waits for the other's: both see the empty table before either inserts.
        val gated =
            object : BillNumberSequenceRepository by sequence {
                override fun find(period: String): Long? {
                    val found = sequence.find(period)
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
        assertEquals("RE-261103-42", write { allocator().next() })
    }

    /**
     * The inline seed as accounting's clearing bill runs it: no [BillNumberAllocator.ensureSeeded], a READ COMMITTED
     * write transaction, [BillNumberAllocator.next] on a month without a row, no retry. Where writers overlap, both
     * callers find no row before the seed lock (a latch on the first two lookups), the first holds its transaction
     * open for 200 ms after seeding, and the other waits on `EcrLocks.BILL_NUMBER_SEED`, then re-reads the committed
     * row and draws the next number. Without the lock the other's re-check still sees no row and its insert fails on
     * `bill_number_sequence_period_unique`. On SQLite the writers serialise, so the case only shows the serialised
     * result and exercises no lock.
     */
    @Test
    fun `two read-committed first issuances of an unseeded month get consecutive numbers`() {
        billsNumbered("RE-261101-41")
        val bothFoundNoRow = CountDownLatch(2)
        val metBehindLatch = AtomicInteger()
        val firstReads = AtomicInteger()
        val gated =
            object : BillNumberSequenceRepository by sequence {
                override fun find(period: String): Long? {
                    val found = sequence.find(period)
                    if (writersOverlap && firstReads.incrementAndGet() <= 2) {
                        bothFoundNoRow.countDown()
                        if (bothFoundNoRow.await(LATCH_SECONDS, TimeUnit.SECONDS)) metBehindLatch.incrementAndGet()
                    }
                    return found
                }
            }
        val numbers = allocator(gated)

        val issued =
            runBlocking {
                List(2) {
                    async(Dispatchers.IO) {
                        engine.transactor.run(write = true, isolation = Isolation.READ_COMMITTED) {
                            val number = numbers.next()
                            Thread.sleep(HOLD_MS) // hold the new row and the seed lock while the other caller queues
                            number
                        }
                    }
                }.awaitAll()
            }

        if (writersOverlap) assertEquals(2, metBehindLatch.get(), "both callers must have found no row before either seeded")
        assertEquals(setOf("RE-261103-42", "RE-261103-43"), issued.toSet())
        assertEquals(1L, write { countRows() }, "exactly one counter row")
        assertEquals("RE-261103-44", write { allocator().next() }, "both increments committed")
    }

    /** The bill's transaction runs past midnight on the last of the month: the month it issues in was never seeded. */
    @Test
    fun `the month rolls over between seed and issue`() {
        clock = LocalDateTime(2026, 11, 30, 23, 59)
        val numbers = allocator()
        runBlocking { numbers.ensureSeeded() }

        clock = LocalDateTime(2026, 12, 1, 0, 0)

        assertEquals("RE-261201-0", write { numbers.next() }, "December seeds inline, its first bill is 0")
        assertEquals("RE-261201-1", write { numbers.next() })
        assertEquals(2L, write { sequence.find("2612") })
        assertEquals(0L, write { sequence.find("2611") }, "November was seeded and nothing was drawn from it")
    }

    private fun countRows(): Long =
        engine.driver
            .executeQuery(
                null,
                "SELECT COUNT(*) FROM bill_number_sequence",
                { cursor ->
                    cursor.next()
                    QueryResult.Value(cursor.getLong(0) ?: 0L)
                },
                0,
            ).value

    private companion object {
        const val LATCH_SECONDS = 10L
        const val HOLD_MS = 200L
    }
}
