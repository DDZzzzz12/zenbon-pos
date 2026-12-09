package org.example.project.features.voucher

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.runBlocking
import kotlinx.datetime.LocalDateTime
import org.example.project.core.data.service.NumberTrackerCleanupService
import org.example.project.db.DatabaseEngine
import org.example.project.db.EcrTestSeeds
import org.example.project.features.voucher.data.repository.VoucherRepositoryImpl
import org.example.project.features.voucher.data.service.VoucherNumberAllocator
import org.example.project.features.voucher.data.service.VoucherNumberTracker
import org.example.project.features.voucher.domain.models.NewVoucher
import org.example.project.features.voucher.domain.repository.VoucherRepository
import org.example.project.money.Decimal
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * Behaviour [VoucherNumberAllocator] must show on every engine: `G<year>-<nnnn>` from the count of the clock
 * year's vouchers, unique among concurrent reservations of one process, gapless (a released number is
 * handed out again), the year taken from the injected clock and the count half-open.
 */
abstract class VoucherNumberAllocatorContract {
    abstract fun newEngine(): DatabaseEngine

    /** Cleanup that must run once the engine is closed (deleting a database file). */
    protected open fun afterEngineClosed() = Unit

    private lateinit var engine: DatabaseEngine
    private lateinit var repository: VoucherRepositoryImpl

    /** The clock the repository stamps a created voucher with. */
    private var createdAt = LocalDateTime(2026, 6, 1, 12, 0, 0, 0)

    /** The clock the allocator takes the year from. */
    private var reservedAt = LocalDateTime(2026, 6, 1, 12, 0, 0, 0)

    private var session = 0L
    private var product = 0L
    private val vatId = "V0"

    @BeforeEach
    fun setUpContract() {
        // VoucherNumberTracker registers with the cleanup service on first use; the server's DI creates it at start.
        runCatching { NumberTrackerCleanupService.getInstance() }.getOrElse { NumberTrackerCleanupService() }
        VoucherNumberTracker.clearAll()
        engine = newEngine()
        repository = VoucherRepositoryImpl(engine) { createdAt }
        write {
            val driver = engine.driver
            val employee = EcrTestSeeds.employee(driver, UUID.randomUUID())
            EcrTestSeeds.vat(driver, vatId)
            session = EcrTestSeeds.tableSession(driver, EcrTestSeeds.rTable(driver, EcrTestSeeds.locationType(driver)), employee)
            product = EcrTestSeeds.product(driver, EcrTestSeeds.productCategory(driver))
        }
    }

    @AfterEach
    fun closeEngine() {
        VoucherNumberTracker.clearAll()
        engine.close()
        afterEngineClosed()
    }

    private fun <T> write(block: () -> T): T = runBlocking { engine.transactor.run(write = true, block = block) }

    private fun allocator(vouchers: VoucherRepository = repository) = VoucherNumberAllocator(vouchers, engine.transactor) { reservedAt }

    /** A fresh order line to sell a voucher on (seeded one at a time: the seed's id lookup is not concurrency-safe). */
    private fun line(): Long = write { EcrTestSeeds.orderItem(engine.driver, session, product, vatId) }

    /** Inserts voucher [number] on [onLine], stamped [at]. */
    private fun sold(
        number: String,
        at: LocalDateTime = createdAt,
        onLine: Long = line(),
    ) {
        createdAt = at
        write { repository.create(NewVoucher(number, onLine, Decimal.parse("10.00"))) }
    }

    @Test
    fun `the first number of a year is G2026-0001`() {
        val numbers = allocator()
        val first = runBlocking { numbers.reserve() }
        assertEquals("G2026-0001", first)

        sold(first)
        numbers.release(first)

        assertEquals("G2026-0002", runBlocking { numbers.reserve() })
    }

    @Test
    fun `two concurrent reservations get distinct numbers`() {
        // Both reservations read the count before either has reserved: the first two counts wait for each
        // other, so both compute G2026-0001 and the tracker has to decide.
        val bothRead = CountDownLatch(2)
        val counts = AtomicInteger()
        val waitedTogether = AtomicInteger()
        val gated =
            object : VoucherRepository by repository {
                override fun countCreatedBetween(
                    from: LocalDateTime,
                    until: LocalDateTime,
                ): Long {
                    val count = repository.countCreatedBetween(from, until)
                    if (counts.incrementAndGet() <= 2) {
                        bothRead.countDown()
                        if (bothRead.await(10, TimeUnit.SECONDS)) waitedTogether.incrementAndGet()
                    }
                    return count
                }
            }
        val numbers = allocator(gated)
        val lines = listOf(line(), line())

        val sold =
            runBlocking {
                lines
                    .map { onLine ->
                        async(Dispatchers.IO) {
                            val number = numbers.reserve()
                            sold(number, onLine = onLine)
                            number
                        }
                    }.awaitAll()
            }
        sold.forEach(numbers::release)

        assertEquals(2, waitedTogether.get(), "both reservations must have read the count before either reserved")
        assertEquals(setOf("G2026-0001", "G2026-0002"), sold.toSet())
        assertTrue(counts.get() > 2, "the losing reservation must have counted again")
    }

    @Test
    fun `a released number is reused`() {
        val numbers = allocator()
        val first = runBlocking { numbers.reserve() }
        numbers.release(first)

        assertEquals(first, runBlocking { numbers.reserve() }, "a sale that inserted nothing must give its number back")
    }

    @Test
    fun `the year comes from the clock`() {
        sold("G2025-0001", at = LocalDateTime(2025, 12, 31, 23, 59, 59, 0))
        reservedAt = LocalDateTime(2026, 1, 1, 0, 0, 0, 0)

        assertEquals("G2026-0001", runBlocking { allocator().reserve() })
    }

    @Test
    fun `count is half-open`() {
        val y2026 = LocalDateTime(2026, 1, 1, 0, 0, 0, 0)
        val y2027 = LocalDateTime(2027, 1, 1, 0, 0, 0, 0)
        sold("G2027-0001", at = y2027)

        assertEquals(0, write { repository.countCreatedBetween(y2026, y2027) }, "until is exclusive")
        assertEquals("G2026-0001", runBlocking { allocator().reserve() })

        sold("G2026-0001", at = y2026)
        assertEquals(1, write { repository.countCreatedBetween(y2026, y2027) }, "from is inclusive")
    }
}
