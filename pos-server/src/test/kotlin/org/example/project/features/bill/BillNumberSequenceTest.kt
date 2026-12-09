package org.example.project.features.bill

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.runBlocking
import kotlinx.datetime.toJavaLocalDate
import org.example.project.features.bill.data.repository.BillNumberSequenceRepositoryImpl
import org.example.project.features.bill.data.service.BillNumberAllocator
import org.example.project.features.bill.domain.repository.BillNumberSequenceRepository
import org.example.project.features.bill.domain.repository.BillRepository
import org.example.project.testutils.seed.TestDbScope
import org.example.project.testutils.seed.sales.BillRow
import org.example.project.testutils.seed.sales.historicBill
import org.example.project.testutils.seed.sales.sessionOwner
import org.example.project.utils.formatter.currentTimeStamp
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import java.time.format.DateTimeFormatter
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

/**
 * The month counter behind `bill_number` (real-TSE QA rt12, finding d), through [BillNumberAllocator] on the TestDb
 * engine, seeded before the transaction and drawn inside it. Sequential semantics, plus two first-of-month seeders at
 * once. The issuance concurrency lives in `BillNumberConcurrencyPostgresTest` and the allocator's contract.
 *
 * On TestDb (step 5 S4e) the seed lock `EcrLocks.BILL_NUMBER_SEED` is a real advisory lock, so the H2 race (both
 * seeders insert, the loser's unique violation is swallowed) cannot happen; the race test now proves the Postgres
 * shape of the same promise: both seeders miss the row before the lock, the lock serialises them, one row, no 500.
 */
@Tag("testdb")
@DisplayName("Bill numbers come from a gapless per-month counter")
class BillNumberSequenceTest {
    private lateinit var db: TestDbScope
    private lateinit var numbers: BillNumberAllocator
    private lateinit var repo: BillRepository

    private val today: String
        get() = currentTimeStamp().date.toJavaLocalDate().format(DateTimeFormatter.ofPattern("yyMMdd"))

    @BeforeEach
    fun setUp() {
        db = TestDbScope.open()
        numbers = db.seed.repository()
        repo = db.seed.repository()
    }

    @AfterEach
    fun tearDown() = db.close()

    private fun issue(): String =
        runBlocking {
            numbers.ensureSeeded()
            db.engine.transactor.run(write = true) { numbers.next() }
        }

    @Test
    fun `a month without bills starts at 0 and counts up by one`() {
        assertEquals(listOf("RE-$today-0", "RE-$today-1", "RE-$today-2"), List(3) { issue() })
    }

    @Test
    fun `an upgraded month continues past the highest number already issued, not past the count`() {
        // One bill in the month, but numbered 41: the old count(*) would have answered 1 — a
        // number that may already exist. The counter must start past every issued number.
        val session = db.seed.tableWithSession("SEQ1")
        val sameMonthOtherDay = "RE-${today.substring(0, 4)}01-41"
        val startedAt =
            db.seed
                .read {
                    db.seed.repository<org.example.project.features.table.domain.repository.TableSessionRepository>().findById(session.sessionId)!!
                }.startTime
        db.seed.historicBill(BillRow(db.seed.sessionOwner(session.sessionId), session.sessionId, sameMonthOtherDay, "1", "1", startedAt, currentTimeStamp()))

        assertEquals("RE-$today-42", issue())
        assertEquals("RE-$today-43", issue())
    }

    @Test
    fun `a rolled-back issuance hands its number to the next bill, leaving no gap`() {
        assertEquals("RE-$today-0", issue())
        assertFailsWith<IllegalStateException> {
            runBlocking {
                db.engine.transactor.run(write = true) {
                    repo.generatedBillNumber()
                    error("bill write failed after the number was drawn")
                }
            }
        }
        assertEquals("RE-$today-1", issue(), "the failed bill's number is reissued")
        Unit
    }

    /**
     * Both seeders read the empty table before the seed lock, released together by a latch, so both go for the lock;
     * the lock serialises them and the second must neither fail (it would be a 500) nor write a second row.
     */
    @Test
    fun `two first-of-month seeders insert one row, no 500`() {
        val beforeLock = CountDownLatch(2)
        val reads = AtomicInteger()
        val sequence = BillNumberSequenceRepositoryImpl(db.engine)
        val gated =
            object : BillNumberSequenceRepository by sequence {
                override fun find(period: String): Long? {
                    val found = sequence.find(period)
                    if (reads.incrementAndGet() <= 2) {
                        beforeLock.countDown()
                        assertTrue(beforeLock.await(LATCH_SECONDS, TimeUnit.SECONDS), "the other seeder never read")
                    }
                    return found
                }
            }
        val racing = BillNumberAllocator(gated, db.engine)

        runBlocking { List(2) { async(Dispatchers.IO) { racing.ensureSeeded() } }.awaitAll() }

        assertEquals(1L, db.sql.long("SELECT count(*) FROM bill_number_sequence"), "exactly one counter row")
        assertEquals("RE-$today-0", issue(), "the seeded counter issues")
    }

    private companion object {
        const val LATCH_SECONDS = 10L
    }
}
