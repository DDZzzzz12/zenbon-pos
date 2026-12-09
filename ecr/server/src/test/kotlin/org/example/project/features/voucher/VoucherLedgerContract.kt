package org.example.project.features.voucher

import app.cash.sqldelight.db.QueryResult
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.datetime.LocalDateTime
import org.example.project.core.domain.enums.voucher.VoucherInvalidationSource
import org.example.project.core.domain.models.setup.VoucherSourceType
import org.example.project.db.DatabaseEngine
import org.example.project.db.DbErrorKind
import org.example.project.db.EcrTestSeeds
import org.example.project.db.Isolation
import org.example.project.features.voucher.data.repository.VoucherRedeemRepositoryImpl
import org.example.project.features.voucher.data.repository.VoucherRepositoryImpl
import org.example.project.features.voucher.domain.models.NewVoucherRedeem
import org.example.project.features.voucher.domain.models.VoucherDebit
import org.example.project.features.voucher.domain.repository.VoucherRepository
import org.example.project.features.voucher.domain.service.VoucherLedger
import org.example.project.money.Decimal
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import java.sql.SQLException
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Behaviour [VoucherLedger] must show on every engine: a debit lands only on the balance it read (a
 * compare-and-set, no row lock), so two tills redeeming one voucher at once can neither overdraw it nor lose
 * an update, and a redemption is recorded as given.
 *
 * Each concurrent case runs two threads, each in its own `engine.transactor.run(write = true)`: thread A
 * debits, then holds its transaction open until B has started and 300 ms have passed, so B's debit runs
 * against A's uncommitted one. On SQLite B's `BEGIN IMMEDIATE` waits behind A, so B reads A's committed
 * balance and only the PostgreSQL leg exercises the compare-and-set miss (B's `UPDATE` waits on A's row,
 * re-evaluates its `WHERE` after A commits and changes nothing). The cases that drive a miss through a
 * repository double exercise it on both legs.
 */
abstract class VoucherLedgerContract {
    abstract fun newEngine(): DatabaseEngine

    /** Cleanup that must run once the engine is closed (deleting a database file). */
    protected open fun afterEngineClosed() = Unit

    protected lateinit var engine: DatabaseEngine
    protected lateinit var vouchers: VoucherRepositoryImpl
    private lateinit var redeems: VoucherRedeemRepositoryImpl

    private val t0 = LocalDateTime(2030, 1, 1, 10, 0, 0, 0)

    /** The ledger's clock. */
    private var clock = LocalDateTime(2030, 1, 2, 9, 30, 15, 250_000_000)

    private var line = 0L
    private var paymentType = 0L
    private var session = 0L
    private var product = 0L
    private lateinit var employee: UUID
    private val numbers = AtomicInteger()

    @BeforeEach
    fun setUpContract() {
        engine = newEngine()
        vouchers = VoucherRepositoryImpl(engine) { t0 }
        redeems = VoucherRedeemRepositoryImpl(engine) { clock }
        write {
            val driver = engine.driver
            employee = EcrTestSeeds.employee(driver, UUID.randomUUID())
            EcrTestSeeds.vat(driver, "V19")
            session = EcrTestSeeds.tableSession(driver, EcrTestSeeds.rTable(driver, EcrTestSeeds.locationType(driver)), employee)
            product = EcrTestSeeds.product(driver, EcrTestSeeds.productCategory(driver))
            line = EcrTestSeeds.orderItem(driver, session, product, "V19", ordersId = EcrTestSeeds.order(driver, session, employee))
            paymentType = seedPaymentType()
        }
    }

    @AfterEach
    fun closeEngine() {
        engine.close()
        afterEngineClosed()
    }

    protected fun <T> write(block: () -> T): T = runBlocking { engine.transactor.run(write = true, block = block) }

    protected fun ledger(repository: VoucherRepository = vouchers) = VoucherLedger(repository, redeems) { clock }

    /** A voucher of [original] with [remaining] left (stored text, scale 2); returns its id. */
    protected fun voucher(
        original: String,
        remaining: String = original,
    ): Long = write { EcrTestSeeds.voucher(engine.driver, line, "G2030-%04d".format(numbers.incrementAndGet()), original, remaining, t0) }

    /** A fresh voucher payment on a fresh bill; returns the payment id. */
    protected fun payment(): Long = write { EcrTestSeeds.payment(engine.driver, EcrTestSeeds.bill(engine.driver, session, employee), paymentType) }

    protected fun remaining(voucherId: Long): String = write { checkNotNull(vouchers.findById(voucherId)).remainingValue.toPlainString() }

    /** The number of `voucher_redeem` rows of [voucherId]. */
    protected fun redemptions(voucherId: Long): Long =
        write {
            engine.driver
                .executeQuery(null, "SELECT COUNT(*) FROM voucher_redeem WHERE voucher_id = ?", { c ->
                    c.next()
                    QueryResult.Value(checkNotNull(c.getLong(0)))
                }, 1) { bindLong(0, voucherId) }
                .value
        }

    /** One till's redemption, as the bill does it: debit, and record the redemption when it landed. */
    private fun redeem(
        voucherId: Long,
        amount: Decimal,
        paymentId: Long,
    ): VoucherDebit {
        val ledger = ledger()
        val debit = ledger.debit(voucherId, amount)
        if (debit is VoucherDebit.Debited) {
            ledger.recordRedemption(NewVoucherRedeem(voucherId, paymentId, amount, VoucherSourceType.INTERNAL, debit.voucher.voucherNumber))
        }
        return debit
    }

    /**
     * Two tills redeem [amount] from [voucherId] at once: A debits first and holds its transaction open until B
     * has started and 300 ms have passed; B runs in [isolationOfB]. Returns (A's outcome, B's outcome).
     */
    protected fun race(
        voucherId: Long,
        amount: Decimal,
        isolationOfB: Isolation = Isolation.READ_COMMITTED,
    ): Pair<Result<VoucherDebit>, Result<VoucherDebit>> {
        val paymentA = payment()
        val paymentB = payment()
        val aDebited = CountDownLatch(1)
        val bStarted = CountDownLatch(1)
        return runBlocking {
            val a =
                async(Dispatchers.IO) {
                    runCatching {
                        engine.transactor.run(write = true) {
                            val debit = redeem(voucherId, amount, paymentA)
                            aDebited.countDown()
                            check(bStarted.await(10, TimeUnit.SECONDS)) { "B never started" }
                            Thread.sleep(300)
                            debit
                        }
                    }.also { aDebited.countDown() }
                }
            val b =
                async(Dispatchers.IO) {
                    check(aDebited.await(10, TimeUnit.SECONDS)) { "A never debited" }
                    bStarted.countDown()
                    runCatching {
                        engine.transactor.run(write = true, isolation = isolationOfB) {
                            redeem(voucherId, amount, paymentB)
                        }
                    }
                }
            a.await() to b.await()
        }
    }

    @Test
    fun `two debits that both fit both land`() {
        val id = voucher("50.00")

        val (a, b) = race(id, Decimal.parse("20.00"))

        assertIs<VoucherDebit.Debited>(a.getOrThrow())
        assertIs<VoucherDebit.Debited>(b.getOrThrow())
        assertEquals("10.00", remaining(id))
        assertEquals(2, redemptions(id))
    }

    @Test
    fun `two debits that together overdraw - exactly one lands`() {
        val id = voucher("50.00")

        val (a, b) = race(id, Decimal.parse("30.00"))

        assertIs<VoucherDebit.Debited>(a.getOrThrow(), "the first debit fits the balance and must land")
        val loser = assertIs<VoucherDebit.Insufficient>(b.getOrThrow(), "the second debit must see the first one's balance")
        assertEquals("20.00", loser.remaining.toPlainString())
        assertEquals("20.00", remaining(id))
        assertEquals(1, redemptions(id), "only the debit that landed is recorded")
    }

    @Test
    fun `a debit to exactly zero stamps fully_redeemed_at once`() {
        val id = voucher("50.00", "20.00")
        val first = clock

        val emptied = assertIs<VoucherDebit.Debited>(write { ledger().debit(id, Decimal.parse("20.00")) })
        assertEquals("0.00", emptied.voucher.remainingValue.toPlainString())
        assertEquals(first, emptied.voucher.fullyRedeemedAt)

        clock = LocalDateTime(2030, 1, 3, 8, 0, 0, 0)
        val again = assertIs<VoucherDebit.Debited>(write { ledger().debit(id, Decimal.parse("0.00")) })

        assertEquals(first, again.voucher.fullyRedeemedAt, "a second zero-debit keeps the first stamp")
        assertEquals(first, write { vouchers.findById(id) }!!.fullyRedeemedAt)
        assertEquals("0.00", remaining(id))
    }

    @Test
    fun `a debit that leaves a balance does not stamp fully_redeemed_at`() {
        val id = voucher("50.00")

        val debited = assertIs<VoucherDebit.Debited>(write { ledger().debit(id, Decimal.parse("20.00")) })

        assertEquals("30.00", debited.voucher.remainingValue.toPlainString())
        assertNull(debited.voucher.fullyRedeemedAt)
    }

    @Test
    fun `debits are exact`() {
        val id = voucher("0.30")

        write { ledger().debit(id, Decimal.parse("0.10")) }
        val last = assertIs<VoucherDebit.Debited>(write { ledger().debit(id, Decimal.parse("0.20")) })

        assertEquals("0.00", remaining(id))
        assertTrue(last.voucher.isFullyRedeemed)
        assertEquals(clock, last.voucher.fullyRedeemedAt)
    }

    @Test
    fun `an insufficient balance writes nothing`() {
        val id = voucher("50.00", "19.99")

        val outcome = assertIs<VoucherDebit.Insufficient>(write { ledger().debit(id, Decimal.parse("20.00")) })

        assertEquals("19.99", outcome.remaining.toPlainString())
        assertEquals("19.99", remaining(id))
    }

    @Test
    fun `a miss re-reads the committed balance and debits it`() {
        val id = voucher("50.00")
        val casCalls = AtomicInteger()
        // The first compare-and-set finds the balance moved underneath it, as when another till committed.
        val moved =
            object : VoucherRepository by vouchers {
                override fun compareAndSetBalance(
                    id: Long,
                    expected: Decimal,
                    remaining: Decimal,
                    fullyRedeemedAt: LocalDateTime?,
                ): Boolean {
                    if (casCalls.incrementAndGet() == 1) setBalance(id, "40.00")
                    return vouchers.compareAndSetBalance(id, expected, remaining, fullyRedeemedAt)
                }
            }

        val debited = assertIs<VoucherDebit.Debited>(write { ledger(moved).debit(id, Decimal.parse("20.00")) })

        assertEquals(2, casCalls.get())
        assertEquals("20.00", debited.voucher.remainingValue.toPlainString())
        assertEquals("20.00", remaining(id))
    }

    @Test
    fun `a balance that changes on every attempt fails after 10 misses`() {
        val id = voucher("50.00")
        val casCalls = AtomicInteger()
        val restless =
            object : VoucherRepository by vouchers {
                override fun compareAndSetBalance(
                    id: Long,
                    expected: Decimal,
                    remaining: Decimal,
                    fullyRedeemedAt: LocalDateTime?,
                ): Boolean {
                    setBalance(id, "%d.00".format(49 - casCalls.incrementAndGet()))
                    return vouchers.compareAndSetBalance(id, expected, remaining, fullyRedeemedAt)
                }
            }

        val error = assertFailsWith<IllegalStateException> { write { ledger(restless).debit(id, Decimal.parse("1.00")) } }

        assertEquals("voucher G2030-0001: balance changed concurrently 10 times", error.message)
        assertEquals(10, casCalls.get())
    }

    @Test
    fun `a miss the re-read cannot see fails at once as a serialization failure`() {
        val id = voucher("50.00")
        val casCalls = AtomicInteger()
        // A REPEATABLE_READ snapshot: the compare-and-set misses, and every re-read still shows the old balance.
        val stale =
            object : VoucherRepository by vouchers {
                override fun compareAndSetBalance(
                    id: Long,
                    expected: Decimal,
                    remaining: Decimal,
                    fullyRedeemedAt: LocalDateTime?,
                ): Boolean {
                    casCalls.incrementAndGet()
                    return false
                }
            }

        val error = assertFailsWith<SQLException> { write { ledger(stale).debit(id, Decimal.parse("20.00")) } }

        assertEquals("40001", error.sqlState)
        assertEquals(
            DbErrorKind.SERIALIZATION_FAILURE,
            org.example.project.db.postgres.PostgresErrors
                .kindOf(error),
        )
        assertEquals(1, casCalls.get(), "a snapshot that cannot see the change must not spin")
        assertEquals("50.00", remaining(id))
    }

    @Test
    fun `compareAndSetBalance misses on a stale expectation and changes nothing`() {
        val id = voucher("50.00", "30.00")

        assertFalse(write { vouchers.compareAndSetBalance(id, Decimal.parse("50.00"), Decimal.parse("10.00"), clock) })
        val untouched = write { vouchers.findById(id) }!!
        assertEquals("30.00", untouched.remainingValue.toPlainString())
        assertNull(untouched.fullyRedeemedAt)

        assertFalse(write { vouchers.compareAndSetBalance(9_999, Decimal.parse("30.00"), Decimal.parse("10.00"), null) })
        assertTrue(write { vouchers.compareAndSetBalance(id, Decimal.parse("30"), Decimal.parse("0"), clock) })
        val emptied = write { vouchers.findById(id) }!!
        assertEquals("0.00", emptied.remainingValue.toPlainString())
        assertEquals(clock, emptied.fullyRedeemedAt)
    }

    @Test
    fun `recordRedemption round-trips every field`() {
        val id = voucher("50.00")
        val paymentId = payment()

        val stored = write { ledger().recordRedemption(NewVoucherRedeem(id, paymentId, Decimal.parse("20"), VoucherSourceType.INTERNAL, "G2030-0001")) }

        assertTrue(stored.id > 0)
        assertEquals(id, stored.voucherId)
        assertEquals(paymentId, stored.paymentId)
        assertEquals("20.00", stored.redeemAmount.toPlainString())
        assertEquals(clock, stored.redeemedAt)
        assertEquals(VoucherSourceType.INTERNAL, stored.voucherType)
        assertEquals("G2030-0001", stored.voucherNumber)
        assertNull(stored.zBonId)
        assertNull(stored.reversedByBillId)

        val externalPayment = payment()
        val external =
            write { ledger().recordRedemption(NewVoucherRedeem(null, externalPayment, Decimal.parse("7.50"), VoucherSourceType.EXTERNAL, "EXT-1")) }
        assertNull(external.voucherId)
        assertEquals(VoucherSourceType.EXTERNAL, external.voucherType)
        assertEquals("EXT-1", external.voucherNumber)
        assertTrue(external.id > stored.id)
    }

    @Test
    fun `findByNumber reads the voucher or null`() {
        val id = voucher("50.00")

        assertEquals(id, write { ledger().findByNumber("G2030-0001") }!!.id)
        assertNull(write { ledger().findByNumber("G2030-9999") })
    }

    /**
     * Runs [first] and [second] at once, each in its own write transaction: [first] holds its transaction
     * open until [second] has started and 300 ms have passed, so [second] runs against [first]'s
     * uncommitted write. Returns both outcomes.
     */
    private fun <A, B> raceTwo(
        first: () -> A,
        second: () -> B,
    ): Pair<Result<A>, Result<B>> {
        val firstWrote = CountDownLatch(1)
        val secondStarted = CountDownLatch(1)
        return runBlocking {
            val a =
                async(Dispatchers.IO) {
                    runCatching {
                        engine.transactor.run(write = true) {
                            val outcome = first()
                            firstWrote.countDown()
                            check(secondStarted.await(10, TimeUnit.SECONDS)) { "the second transaction never started" }
                            Thread.sleep(300)
                            outcome
                        }
                    }.also { firstWrote.countDown() }
                }
            val b =
                async(Dispatchers.IO) {
                    check(firstWrote.await(10, TimeUnit.SECONDS)) { "the first transaction never wrote" }
                    secondStarted.countDown()
                    runCatching { engine.transactor.run(write = true) { second() } }
                }
            a.await() to b.await()
        }
    }

    /** The `reversed_by_bill_id` of every redemption of [voucherId], by id. */
    private fun reversals(voucherId: Long): List<Long?> =
        write {
            engine.driver
                .executeQuery(null, "SELECT reversed_by_bill_id FROM voucher_redeem WHERE voucher_id = ? ORDER BY id", { c ->
                    val out = mutableListOf<Long?>()
                    while (c.next().value) out += c.getLong(0)
                    QueryResult.Value(out)
                }, 1) { bindLong(0, voucherId) }
                .value
        }

    /** A fresh bill; returns its id (the Storno bill of a reversal). */
    private fun stornoBill(): Long = write { EcrTestSeeds.bill(engine.driver, session, employee) }

    @Test
    fun `credit restores exactly and clears fully_redeemed_at`() {
        val id = voucher("50.00", "0.00")
        write { engine.driver.execute(null, "UPDATE voucher SET fully_redeemed_at = '2030-01-01T11:00:00.000000' WHERE id = $id", 0) }

        val credited = assertNotNull(write { ledger().credit(id, Decimal.parse("20.1")) })

        assertEquals("20.10", credited.remainingValue.toPlainString())
        assertNull(credited.fullyRedeemedAt)
        write { ledger().credit(id, Decimal.parse("0.20")) }
        assertEquals("20.30", remaining(id))
        assertNull(write { vouchers.findById(id) }!!.fullyRedeemedAt)
        assertNull(write { ledger().credit(9_999, Decimal.parse("1.00")) }, "an unknown voucher is credited nothing")
    }

    @Test
    fun `a credit miss re-reads the committed balance and credits it`() {
        val id = voucher("50.00", "10.00")
        val casCalls = AtomicInteger()
        val moved =
            object : VoucherRepository by vouchers {
                override fun compareAndSetBalance(
                    id: Long,
                    expected: Decimal,
                    remaining: Decimal,
                    fullyRedeemedAt: LocalDateTime?,
                ): Boolean {
                    if (casCalls.incrementAndGet() == 1) setBalance(id, "5.00")
                    return vouchers.compareAndSetBalance(id, expected, remaining, fullyRedeemedAt)
                }
            }

        val credited = assertNotNull(write { ledger(moved).credit(id, Decimal.parse("20.00")) })

        assertEquals(2, casCalls.get())
        assertEquals("25.00", credited.remainingValue.toPlainString())
    }

    @Test
    fun `reverseRedemptions restores each voucher and stamps every redemption`() {
        val first = voucher("50.00", "0.00")
        val second = voucher("30.00", "25.00")
        val paymentA = payment()
        val paymentB = payment()
        val external = payment()
        val untouched = payment()
        val withoutRedemption = payment()
        write {
            ledger().recordRedemption(NewVoucherRedeem(first, paymentA, Decimal.parse("50.00"), VoucherSourceType.INTERNAL, "G2030-0001"))
            ledger().recordRedemption(NewVoucherRedeem(second, paymentB, Decimal.parse("5.00"), VoucherSourceType.INTERNAL, "G2030-0002"))
            ledger().recordRedemption(NewVoucherRedeem(null, external, Decimal.parse("7.00"), VoucherSourceType.EXTERNAL, "EXT"))
            ledger().recordRedemption(NewVoucherRedeem(second, untouched, Decimal.parse("1.00"), VoucherSourceType.INTERNAL, "G2030-0002"))
        }
        val storno = stornoBill()

        val reversed = write { ledger().reverseRedemptions(listOf(paymentA, paymentB, external, withoutRedemption), storno, restoreBalances = true) }

        assertEquals(3, reversed)
        assertEquals("50.00", remaining(first))
        assertEquals("30.00", remaining(second))
        assertEquals(listOf(storno), reversals(first))
        assertEquals(listOf(storno, null), reversals(second), "only the given payments' redemptions are reversed")
        assertEquals(0, write { ledger().reverseRedemptions(emptyList(), storno, restoreBalances = true) })
    }

    @Test
    fun `reverseRedemptions without restore only stamps`() {
        val id = voucher("50.00", "50.00")
        val training = payment()
        write { ledger().recordRedemption(NewVoucherRedeem(id, training, Decimal.parse("20.00"), VoucherSourceType.INTERNAL, "G2030-0001")) }
        val storno = stornoBill()

        assertEquals(1, write { ledger().reverseRedemptions(listOf(training), storno, restoreBalances = false) })

        assertEquals("50.00", remaining(id), "a training Storno leaves the real balance alone")
        assertEquals(listOf(storno), reversals(id))
    }

    /** A Storno restore and another till's redemption on one voucher at once end on the serial result. */
    @Test
    fun `a concurrent credit then debit end on the serial balance`() {
        val id = voucher("50.00", "30.00")

        val (credit, debit) = raceTwo({ ledger().credit(id, Decimal.parse("20.00")) }, { ledger().debit(id, Decimal.parse("10.00")) })

        assertNotNull(credit.getOrThrow())
        assertIs<VoucherDebit.Debited>(debit.getOrThrow())
        assertEquals("40.00", remaining(id), "30 + 20 - 10, never the lost update 20.00 or 50.00")
    }

    @Test
    fun `a concurrent debit then credit end on the serial balance`() {
        val id = voucher("50.00", "30.00")

        val (debit, credit) = raceTwo({ ledger().debit(id, Decimal.parse("10.00")) }, { ledger().credit(id, Decimal.parse("20.00")) })

        assertIs<VoucherDebit.Debited>(debit.getOrThrow())
        assertNotNull(credit.getOrThrow())
        assertEquals("40.00", remaining(id), "30 - 10 + 20, never the lost update 50.00 or 20.00")
    }

    @Test
    fun `invalidateIfUnused, vouchersForItems and relink go to the repository`() {
        val id = voucher("50.00")
        val otherLine = write { EcrTestSeeds.orderItem(engine.driver, session, product, "V19") }

        assertEquals(id, write { ledger().vouchersForItems(listOf(line)) }.getValue(line).id)
        assertTrue(write { ledger().relink(id, otherLine) })
        assertEquals(otherLine, write { vouchers.findById(id) }!!.orderItemId)
        assertTrue(write { ledger().invalidateIfUnused(id, "Order cancelled", VoucherInvalidationSource.ORDER_CANCELLED) })
        assertFalse(write { ledger().invalidateIfUnused(id, "Order cancelled", VoucherInvalidationSource.ORDER_CANCELLED) })
        assertEquals("0.00", remaining(id))
    }

    /** Another till's committed write, in the caller's transaction. */
    private fun setBalance(
        voucherId: Long,
        balance: String,
    ) {
        engine.driver.execute(null, "UPDATE voucher SET remaining_value = ? WHERE id = ?", 2) {
            bindString(0, balance)
            bindLong(1, voucherId)
        }
    }

    private fun seedPaymentType(): Long {
        val driver = engine.driver
        driver.execute(
            null,
            "INSERT INTO payment_type(\"name\", is_cash, is_voucher, creates_receivable, is_active, updated_at) VALUES (?, ?, ?, ?, ?, ?)",
            6,
        ) {
            bindString(0, "Gutschein")
            bindBoolean(1, false)
            bindBoolean(2, true)
            bindBoolean(3, false)
            bindBoolean(4, true)
            bindString(5, "2030-01-01T00:00:00.000000")
        }
        return driver
            .executeQuery(null, "SELECT MAX(id) FROM payment_type", { c ->
                c.next()
                QueryResult.Value(checkNotNull(c.getLong(0)))
            }, 0)
            .value
    }
}
