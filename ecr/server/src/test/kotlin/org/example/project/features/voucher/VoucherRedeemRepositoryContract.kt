package org.example.project.features.voucher

import app.cash.sqldelight.db.QueryResult
import kotlinx.coroutines.runBlocking
import kotlinx.datetime.LocalDateTime
import org.example.project.db.DatabaseEngine
import org.example.project.db.EcrTestRows
import org.example.project.db.EcrTestSeeds
import org.example.project.features.voucher.data.repository.VoucherRedeemRepositoryImpl
import org.example.project.features.voucher.domain.repository.VoucherRedeemRepository
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import java.util.UUID
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Behaviour [VoucherRedeemRepositoryImpl] must show on every engine; each call runs in the engine's write transaction. */
abstract class VoucherRedeemRepositoryContract {
    abstract fun newEngine(): DatabaseEngine

    /** Cleanup that must run once the engine is closed (deleting a database file). */
    protected open fun afterEngineClosed() = Unit

    protected lateinit var engine: DatabaseEngine
    private lateinit var repository: VoucherRedeemRepository

    private lateinit var employee: UUID
    private var session = 0L
    private var paymentType = 0L
    private var voucherId = 0L

    private val t0 = LocalDateTime(2030, 1, 1, 10, 0, 0, 0)

    @BeforeEach
    fun setUpContract() {
        engine = newEngine()
        repository = VoucherRedeemRepositoryImpl(engine) { t0 }
        write {
            val driver = engine.driver
            employee = EcrTestSeeds.employee(driver, UUID.randomUUID())
            EcrTestSeeds.vat(driver, "V19")
            session = EcrTestSeeds.tableSession(driver, EcrTestSeeds.rTable(driver, EcrTestSeeds.locationType(driver)), employee)
            val product = EcrTestSeeds.product(driver, EcrTestSeeds.productCategory(driver))
            val line = EcrTestSeeds.orderItem(driver, session, product, "V19", ordersId = EcrTestSeeds.order(driver, session, employee))
            voucherId = EcrTestSeeds.voucher(driver, line, "G2030-0001", "50.00", "20.00", t0)
            paymentType = seedPaymentType()
        }
    }

    @AfterEach
    fun closeEngine() {
        engine.close()
        afterEngineClosed()
    }

    private fun <T> write(block: () -> T): T = runBlocking { engine.transactor.run(write = true, block = block) }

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

    /** A bill by [by] with one payment; returns (bill id, payment id). */
    private fun billWithPayment(by: UUID = employee): Pair<Long, Long> {
        val bill = EcrTestSeeds.bill(engine.driver, session, by)
        return bill to EcrTestSeeds.payment(engine.driver, bill, paymentType)
    }

    private fun billNumber(billId: Long): String =
        engine.driver
            .executeQuery(null, "SELECT bill_number FROM bill WHERE id = ?", { c ->
                c.next()
                QueryResult.Value(checkNotNull(c.getString(0)))
            }, 1) { bindLong(0, billId) }
            .value

    private fun redeem(
        amount: String,
        at: LocalDateTime,
        voucher: Long? = voucherId,
        by: UUID = employee,
        reversedBy: Long? = null,
    ): Long =
        write {
            val (_, payment) = billWithPayment(by)
            EcrTestSeeds.voucherRedeem(engine.driver, voucher, payment, amount, at, reversedBy)
        }

    private fun at(minute: Int) = LocalDateTime(2030, 1, 1, 10, minute, 0, 0)

    @Test
    fun `history is newest first, ties by id descending`() {
        val oldest = redeem("10.00", at(1))
        val tieFirst = redeem("5.00", at(5))
        val tieSecond = redeem("5", at(5))
        val newest = redeem("10.00", at(9))
        write { engine.driver.execute(null, "UPDATE voucher_redeem SET zbon_id = NULL WHERE id = $oldest", 0) }
        redeem("1.00", at(3), voucher = null)

        val rows = write { repository.history(voucherId) }

        assertEquals(listOf(newest, tieSecond, tieFirst, oldest), rows.map { it.id })
        assertEquals("5.00", rows[1].redeemAmount.toPlainString())
        assertEquals(at(5), rows[1].redeemedAt)
        assertTrue(rows.all { it.employeeId == employee })
        assertTrue(rows.all { it.billNumber.startsWith("B") })
        assertTrue(write { repository.history(9_999) }.isEmpty())
    }

    @Test
    fun `redeemedBetween carries bill number, employee, reversal bill and reason`() {
        val cashier = write { EcrTestSeeds.employee(engine.driver, UUID.randomUUID()) }
        val (stornoBill, _) = write { billWithPayment() }
        write { engine.driver.execute(null, "UPDATE bill SET storno_reason = 'ZAHLARTWECHSEL' WHERE id = $stornoBill", 0) }
        val (bill, payment) = write { billWithPayment(cashier) }
        val reversed = write { EcrTestSeeds.voucherRedeem(engine.driver, voucherId, payment, "20.00", at(10), stornoBill) }

        val row = write { repository.redeemedBetween(at(0), at(59)) }.single()

        assertEquals(reversed, row.id)
        assertEquals("G2030-0001", row.voucherNumber)
        assertEquals("20.00", row.redeemAmount.toPlainString())
        assertEquals(at(10), row.redeemedAt)
        assertEquals("50.00", row.originalValue!!.toPlainString())
        assertEquals("20.00", row.remainingValue!!.toPlainString())
        assertEquals(write { billNumber(bill) }, row.billNumber)
        assertEquals(cashier, row.employeeId)
        assertEquals(write { billNumber(stornoBill) }, row.reversedByBillNumber)
        assertEquals("ZAHLARTWECHSEL", row.reversalReason)
    }

    @Test
    fun `redeemedBetween is inclusive and ordered by redeemed_at, id`() {
        redeem("1.00", LocalDateTime(2030, 1, 1, 10, 9, 59, 999_999_000))
        val late = redeem("1.00", at(15))
        // Inserted after "late" with an earlier time: redeemed_at, not id, decides.
        val atStart = redeem("1.00", at(10))
        val atEnd = redeem("1.00", at(20))
        val sameAsLate = redeem("1.00", at(15))
        redeem("1.00", LocalDateTime(2030, 1, 1, 10, 20, 0, 1_000))
        write { engine.driver.execute(null, "UPDATE voucher_redeem SET redeem_amount = '2.00' WHERE id = $late", 0) }

        val rows = write { repository.redeemedBetween(at(10), at(20)) }

        assertEquals(listOf(atStart, late, sameAsLate, atEnd), rows.map { it.id })
        assertTrue(rows.all { it.reversedByBillNumber == null && it.reversalReason == null })
    }

    @Test
    fun `a legacy redemption without a voucher row has no voucher values`() {
        val legacy = redeem("7.50", at(10), voucher = null)

        val row = write { repository.redeemedBetween(at(0), at(59)) }.single()

        assertEquals(legacy, row.id)
        assertEquals("LEGACY", row.voucherNumber)
        assertEquals("7.50", row.redeemAmount.toPlainString())
        assertNull(row.originalValue)
        assertNull(row.remainingValue)
        assertEquals(employee, row.employeeId)
    }

    /** The `reversed_by_bill_id` of redemption [id]. */
    private fun reversedBy(id: Long): Long? =
        engine.driver
            .executeQuery(null, "SELECT reversed_by_bill_id FROM voucher_redeem WHERE id = ?", { c ->
                c.next()
                QueryResult.Value(c.getLong(0))
            }, 1) { bindLong(0, id) }
            .value

    @Test
    fun `allByPaymentIds lists every redemption of each payment by id, and no key for a payment without one`() {
        val (_, single) = write { billWithPayment() }
        val (_, twice) = write { billWithPayment() }
        val (_, withoutRedemption) = write { billWithPayment() }
        val twiceLate = write { EcrTestSeeds.voucherRedeem(engine.driver, null, twice, "3", at(3)) }
        val onlyOne = write { EcrTestSeeds.voucherRedeem(engine.driver, voucherId, single, "20", at(1)) }
        val twiceEarly = write { EcrTestSeeds.voucherRedeem(engine.driver, null, twice, "4", at(2)) }

        val found = write { repository.allByPaymentIds(listOf(twice, single, withoutRedemption, 9_999)) }

        assertEquals(setOf(single, twice), found.keys)
        assertEquals(listOf(onlyOne), found.getValue(single).map { it.id })
        assertEquals(listOf(twiceLate, twiceEarly).sorted(), found.getValue(twice).map { it.id })
        assertTrue(write { repository.allByPaymentIds(emptyList()) }.isEmpty())
    }

    @Test
    fun `allByPaymentIds reads past 500 payment ids`() {
        val payments = (1..501).map { write { billWithPayment() }.second }
        val last = write { EcrTestSeeds.voucherRedeem(engine.driver, null, payments.last(), "1", at(1)) }
        val first = write { EcrTestSeeds.voucherRedeem(engine.driver, null, payments.first(), "1", at(2)) }

        val found = write { repository.allByPaymentIds(payments.reversed()) }

        assertEquals(mapOf(payments.first() to listOf(first), payments.last() to listOf(last)), found.mapValues { (_, r) -> r.map { it.id } })
    }

    @Test
    fun `byPaymentIds maps each payment to its redemption and ignores the others`() {
        val (_, paymentA) = write { billWithPayment() }
        val (_, paymentB) = write { billWithPayment() }
        val (_, withoutRedemption) = write { billWithPayment() }
        val redeemA = write { EcrTestSeeds.voucherRedeem(engine.driver, voucherId, paymentA, "20", at(1)) }
        val redeemB = write { EcrTestSeeds.voucherRedeem(engine.driver, null, paymentB, "7.50", at(2)) }

        val found = write { repository.byPaymentIds(listOf(paymentB, paymentA, withoutRedemption, 9_999)) }

        assertEquals(setOf(paymentA, paymentB), found.keys)
        val a = found.getValue(paymentA)
        assertEquals(redeemA, a.id)
        assertEquals(voucherId, a.voucherId)
        assertEquals(paymentA, a.paymentId)
        assertEquals("20.00", a.redeemAmount.toPlainString())
        assertEquals(at(1), a.redeemedAt)
        assertEquals("G2030-0001", a.voucherNumber)
        assertNull(a.reversedByBillId)
        assertEquals(redeemB, found.getValue(paymentB).id)
        assertNull(found.getValue(paymentB).voucherId)
        assertTrue(write { repository.byPaymentIds(emptyList()) }.isEmpty())
    }

    @Test
    fun `markReversed stamps exactly the given redemptions`() {
        val first = redeem("10.00", at(1))
        val second = redeem("5.00", at(2))
        val untouched = redeem("1.00", at(3))
        val (stornoBill, _) = write { billWithPayment() }

        assertEquals(2, write { repository.markReversed(listOf(first, second), stornoBill) })

        assertEquals(stornoBill, write { reversedBy(first) })
        assertEquals(stornoBill, write { reversedBy(second) })
        assertNull(write { reversedBy(untouched) })
        assertEquals(0, write { repository.markReversed(emptyList(), stornoBill) })
    }

    /** The repository the Z-Bon closing cases run against: the record implementation, unless a leg swaps in another. */
    protected open fun closingRepository(engine: DatabaseEngine): VoucherRedeemRepository = VoucherRedeemRepositoryImpl(engine) { t0 }

    /** Every column of redemption [id] but `zbon_id`, as text. */
    private fun redeemRow(id: Long) = EcrTestRows.columns(engine.driver, "voucher_redeem", "id", id, REDEEM_COLUMNS_BUT_ZBON)

    private fun putInZBon(
        id: Long,
        zBon: Long,
    ) = engine.driver.execute(null, "UPDATE voucher_redeem SET zbon_id = ? WHERE id = ?", 2) {
        bindLong(0, zBon)
        bindLong(1, id)
    }

    @Test
    fun `closing standingUnclosedIdsIn is strict on both ends, skips reversed and closed redemptions, by id`() {
        val start = at(10)
        val end = at(20)
        val (stornoBill, _) = write { billWithPayment() }
        val late = redeem("1.00", LocalDateTime(2030, 1, 1, 10, 19, 59, 999_999_000))
        redeem("1.00", start)
        val early = redeem("1.00", LocalDateTime(2030, 1, 1, 10, 10, 0, 1_000))
        redeem("1.00", end)
        redeem("1.00", at(15), reversedBy = stornoBill)
        val closed = redeem("1.00", at(15))
        val legacy = redeem("1.00", at(16), voucher = null)
        write {
            putInZBon(closed, EcrTestSeeds.zbon(engine.driver))
            // Rewrites the first redemption last, so on PostgreSQL its row moves behind the others in a heap scan.
            engine.driver.execute(null, "UPDATE voucher_redeem SET voucher_type = voucher_type WHERE id = ?", 1) { bindLong(0, late) }
        }

        assertEquals(listOf(late, early, legacy), write { closingRepository(engine).standingUnclosedIdsIn(start, end) })
    }

    @Test
    fun `closing byZBon returns the closing's redemptions by id`() {
        val second = redeem("2.00", at(2))
        val first = redeem("3.00", at(1))
        val elsewhere = redeem("4.00", at(3))
        redeem("5.00", at(4))
        val zBon =
            write {
                val zBon = EcrTestSeeds.zbon(engine.driver)
                putInZBon(second, zBon)
                putInZBon(first, zBon)
                putInZBon(elsewhere, EcrTestSeeds.zbon(engine.driver))
                engine.driver.execute(null, "UPDATE voucher_redeem SET voucher_type = voucher_type WHERE id = ?", 1) { bindLong(0, second) }
                zBon
            }

        val read = write { closingRepository(engine).byZBon(zBon) }

        assertEquals(listOf(second, first), read.map { it.id })
        assertEquals(listOf("2.00", "3.00"), read.map { it.redeemAmount.toPlainString() }, "money at the column scale")
        assertEquals(listOf(zBon, zBon), read.map { it.zBonId })
        assertEquals(emptyList(), write { closingRepository(engine).byZBon(zBon + 1000) })
    }

    @Test
    fun `closing stampZBon writes only zbon_id and only the given ids`() {
        val rows = listOf(redeem("1.00", at(1)), redeem("2.00", at(2)), redeem("3.00", at(3)))
        val zBon = write { EcrTestSeeds.zbon(engine.driver) }
        val before = write { rows.associateWith(::redeemRow) }
        val closing = closingRepository(engine)

        assertEquals(2, write { closing.stampZBon(listOf(rows[2], rows[0], rows[2], rows[2] + 1000), zBon) })

        write {
            assertEquals(listOf(zBon, null, zBon), rows.map { EcrTestRows.zBonId(engine.driver, "voucher_redeem", "id", it) })
            rows.forEach { assertEquals(before[it], redeemRow(it), "redemption $it: no other column changed") }
        }
        assertEquals(0, write { closing.stampZBon(emptyList(), zBon) })
    }

    @Test
    fun `closing stampZBon chunks past 500 ids`() {
        val (rows, zBon) =
            write {
                val (_, payment) = billWithPayment()
                (1..1_001).map { EcrTestSeeds.voucherRedeem(engine.driver, voucherId, payment, "1.00", t0) } to EcrTestSeeds.zbon(engine.driver)
            }
        val other = redeem("1.00", at(1))

        assertEquals(1_001, write { closingRepository(engine).stampZBon(rows.reversed() + rows.take(3), zBon) })

        assertEquals(1_001L, write { EcrTestRows.countInZBon(engine.driver, "voucher_redeem", zBon) })
        assertNull(write { EcrTestRows.zBonId(engine.driver, "voucher_redeem", "id", other) })
    }

    /** The repository the DSFinV-K export cases run against: the record implementation, unless a leg swaps in another. */
    protected open fun exportRepository(engine: DatabaseEngine): VoucherRedeemRepository = VoucherRedeemRepositoryImpl(engine) { t0 }

    @Test
    fun `export reversedByBills groups the redemptions each Storno bill reversed, by id`() {
        val (stornoA, _) = write { billWithPayment() }
        val (stornoB, _) = write { billWithPayment() }
        val (reversedNothing, _) = write { billWithPayment() }
        val (notAsked, _) = write { billWithPayment() }
        val b1 = redeem("1.00", at(1), reversedBy = stornoB)
        val a1 = redeem("2.50", at(2), reversedBy = stornoA)
        val standing = redeem("3.00", at(3))
        val a2 = redeem("4.00", at(4), voucher = null, reversedBy = stornoA)
        val elsewhere = redeem("5.00", at(5), reversedBy = notAsked)
        // Rewrites the lowest of stornoA's rows last, so a PostgreSQL heap scan meets it after the other.
        write { engine.driver.execute(null, "UPDATE voucher_redeem SET voucher_type = voucher_type WHERE id = ?", 1) { bindLong(0, a1) } }

        val found = write { exportRepository(engine).reversedByBills(listOf(stornoA, reversedNothing, stornoB, stornoA)) }

        assertEquals(
            mapOf(stornoA to listOf(a1, a2), reversedNothing to emptyList(), stornoB to listOf(b1)),
            found.mapValues { (_, rows) -> rows.map { it.id } },
            "every asked bill a key, rows by id",
        )
        val (first, second) = found.getValue(stornoA)
        assertEquals(listOf("2.50", "4.00"), listOf(first, second).map { it.redeemAmount.toPlainString() }, "money at the column scale")
        assertEquals(listOf(stornoA, stornoA), listOf(first, second).map { it.reversedByBillId })
        assertEquals(listOf(voucherId, null), listOf(first, second).map { it.voucherId })
        assertEquals(at(2), first.redeemedAt)
        assertTrue(listOf(standing, elsewhere).none { id -> found.values.flatten().any { it.id == id } })
        assertTrue(write { exportRepository(engine).reversedByBills(emptyList()) }.isEmpty())
    }

    @Test
    fun `export reversedByBills chunks past 500 bill ids`() {
        val (bills, rows) =
            write {
                val (_, payment) = billWithPayment()
                val bills = (1..1_001).map { billWithPayment().first }
                // The first bill reverses the last redemption, so the first chunk holds the highest redemption ids.
                val rows = bills.reversed().map { bill -> EcrTestSeeds.voucherRedeem(engine.driver, voucherId, payment, "1.00", t0, bill) }.reversed()
                bills to rows
            }

        val found = write { exportRepository(engine).reversedByBills(bills.reversed()) }

        assertEquals(bills.zip(rows).associate { (bill, row) -> bill to listOf(row) }, found.mapValues { (_, list) -> list.map { it.id } })
    }

    private companion object {
        val REDEEM_COLUMNS_BUT_ZBON =
            listOf("voucher_id", "payment_id", "redeem_amount", "redeemed_at", "voucher_type", "voucher_number", "reversed_by_bill_id")
    }
}
