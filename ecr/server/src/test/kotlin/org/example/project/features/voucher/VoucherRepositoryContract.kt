package org.example.project.features.voucher

import app.cash.sqldelight.db.QueryResult
import app.cash.sqldelight.db.SqlCursor
import app.cash.sqldelight.db.SqlDriver
import app.cash.sqldelight.db.SqlPreparedStatement
import kotlinx.coroutines.runBlocking
import kotlinx.datetime.LocalDateTime
import org.example.project.core.domain.enums.voucher.VoucherInvalidationSource
import org.example.project.core.domain.enums.voucher.VoucherStatus
import org.example.project.db.DatabaseEngine
import org.example.project.db.EcrTestRows
import org.example.project.db.EcrTestSeeds
import org.example.project.features.voucher.data.repository.VoucherRepositoryImpl
import org.example.project.features.voucher.domain.models.NewVoucher
import org.example.project.features.voucher.domain.repository.VoucherRepository
import org.example.project.money.Decimal
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import java.util.UUID
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Behaviour [VoucherRepositoryImpl] must show on every engine; each call runs in the engine's write transaction. */
abstract class VoucherRepositoryContract {
    abstract fun newEngine(): DatabaseEngine

    /** Cleanup that must run once the engine is closed (deleting a database file). */
    protected open fun afterEngineClosed() = Unit

    protected lateinit var engine: DatabaseEngine
    protected lateinit var repository: VoucherRepository

    /** The employee of the session, the order and every bill unless a test says otherwise. */
    protected lateinit var employee: UUID
    private var session = 0L
    private var product = 0L
    private val vatId = "V19"

    protected val t0 = LocalDateTime(2030, 1, 1, 10, 0, 0, 0)

    @BeforeEach
    fun setUpContract() {
        engine = newEngine()
        repository = VoucherRepositoryImpl(engine) { t0 }
        write {
            val driver = engine.driver
            employee = EcrTestSeeds.employee(driver, UUID.randomUUID())
            EcrTestSeeds.vat(driver, vatId)
            session = EcrTestSeeds.tableSession(driver, EcrTestSeeds.rTable(driver, EcrTestSeeds.locationType(driver)), employee)
            product = EcrTestSeeds.product(driver, EcrTestSeeds.productCategory(driver))
        }
    }

    @AfterEach
    fun closeEngine() {
        engine.close()
        afterEngineClosed()
    }

    protected fun <T> write(block: () -> T): T = runBlocking { engine.transactor.run(write = true, block = block) }

    /** An order line linked to an order by [employee], as a table-session voucher is. */
    private fun orderLine(by: UUID = employee): Long =
        EcrTestSeeds.orderItem(engine.driver, session, product, vatId, ordersId = EcrTestSeeds.order(engine.driver, session, by))

    /** A voucher on its own order line; [remaining] defaults to [original]. */
    protected fun voucher(
        number: String,
        original: String = "50.00",
        remaining: String = original,
        createdAt: LocalDateTime = t0,
        status: String = "ACTIVE",
        fullyRedeemedAt: LocalDateTime? = null,
    ): Long =
        write {
            EcrTestSeeds.voucher(engine.driver, orderLine(), number, original, remaining, createdAt, status, fullyRedeemedAt)
        }

    private fun at(minute: Int) = LocalDateTime(2030, 1, 1, 10, minute, 0, 0)

    @Test
    fun `findByNumber returns every field`() {
        val line = write { orderLine() }
        val id = write { EcrTestSeeds.voucher(engine.driver, line, "G2030-0001", "50", "20.5", LocalDateTime(2030, 1, 1, 9, 0, 0, 123_000)) }
        val zbon = write { EcrTestSeeds.zbon(engine.driver) }
        write {
            engine.driver.execute(
                null,
                "UPDATE voucher SET zbon_id = ?, invalidation_reason = ?, invalidated_at = ?, invalidation_source = ? WHERE id = ?",
                5,
            ) {
                bindLong(0, zbon)
                bindString(1, "Storno: B1")
                bindString(2, "2030-01-02T08:00:00.000000")
                bindString(3, "BILL_STORNO")
                bindLong(4, id)
            }
        }

        val read = assertNotNull(write { repository.findByNumber("G2030-0001") })

        assertEquals(id, read.id)
        assertEquals(line, read.orderItemId)
        assertEquals("G2030-0001", read.voucherNumber)
        assertEquals(0, read.originalValue.compareTo(Decimal.parse("50.00")))
        assertEquals("50.00", read.originalValue.toPlainString())
        assertEquals("20.50", read.remainingValue.toPlainString())
        assertEquals("29.50", read.totalRedeemed.toPlainString())
        assertFalse(read.isFullyRedeemed)
        assertEquals(LocalDateTime(2030, 1, 1, 9, 0, 0, 123_000), read.createdAt)
        assertNull(read.fullyRedeemedAt)
        assertEquals(zbon, read.zBonId)
        assertEquals(VoucherStatus.ACTIVE, read.status)
        assertEquals("Storno: B1", read.invalidationReason)
        assertEquals(LocalDateTime(2030, 1, 2, 8, 0, 0, 0), read.invalidatedAt)
        assertEquals(VoucherInvalidationSource.BILL_STORNO, read.invalidationSource)
        assertEquals(employee, read.employeeId)
        assertNull(write { repository.findByNumber("g2030-0001") }, "the number lookup is exact")
        assertNull(write { repository.findByNumber("NOPE") })
    }

    @Test
    fun `create stores the full value as remaining, stamped now and ACTIVE`() {
        val line = write { orderLine() }

        val created = write { repository.create(NewVoucher("G2030-0007", line, Decimal.parse("25.495"))) }

        assertEquals("G2030-0007", created.voucherNumber)
        assertEquals(line, created.orderItemId)
        assertEquals("25.50", created.originalValue.toPlainString(), "written at the column's scale 2, HALF_UP")
        assertEquals("25.50", created.remainingValue.toPlainString())
        assertEquals(t0, created.createdAt)
        assertEquals(VoucherStatus.ACTIVE, created.status)
        assertNull(created.fullyRedeemedAt)
        assertEquals(employee, created.employeeId)
        assertEquals(created, write { repository.findById(created.id) })
        assertNull(write { repository.findById(created.id + 1) })
    }

    @Test
    fun `create refuses a taken number`() {
        write { repository.create(NewVoucher("G2030-0008", orderLine(), Decimal.parse("10.00"))) }

        assertFailsWith<Exception> { write { repository.create(NewVoucher("G2030-0008", orderLine(), Decimal.parse("10.00"))) } }
        assertEquals(1, write { repository.countCreatedBetween(t0, LocalDateTime(2031, 1, 1, 0, 0, 0, 0)) })
    }

    @Test
    fun `employee id falls back from order to bill to duplicated bill`() {
        val orderEmployee = write { EcrTestSeeds.employee(engine.driver, UUID.randomUUID()) }
        val billEmployee = write { EcrTestSeeds.employee(engine.driver, UUID.randomUUID()) }
        val dupEmployee = write { EcrTestSeeds.employee(engine.driver, UUID.randomUUID()) }
        write {
            val driver = engine.driver
            val bill = EcrTestSeeds.bill(driver, session, billEmployee)
            val dupBill = EcrTestSeeds.bill(driver, session, dupEmployee)
            val order = EcrTestSeeds.order(driver, session, orderEmployee)
            // The order wins over both bills, the bill over the duplicated-from bill.
            val all = EcrTestSeeds.orderItem(driver, session, product, vatId, ordersId = order, billId = bill, duplicatedFromBillId = dupBill)
            val billAndDup = EcrTestSeeds.orderItem(driver, session, product, vatId, billId = bill, duplicatedFromBillId = dupBill)
            val dupOnly = EcrTestSeeds.orderItem(driver, session, product, vatId, duplicatedFromBillId = dupBill)
            val none = EcrTestSeeds.orderItem(driver, session, product, vatId)
            EcrTestSeeds.voucher(driver, all, "ORDER", "1.00", "1.00", t0)
            EcrTestSeeds.voucher(driver, billAndDup, "BILL", "1.00", "1.00", t0)
            EcrTestSeeds.voucher(driver, dupOnly, "DUP", "1.00", "1.00", t0)
            EcrTestSeeds.voucher(driver, none, "NONE", "1.00", "1.00", t0)
        }

        assertEquals(orderEmployee, write { repository.findByNumber("ORDER") }!!.employeeId)
        assertEquals(billEmployee, write { repository.findByNumber("BILL") }!!.employeeId)
        assertEquals(dupEmployee, write { repository.findByNumber("DUP") }!!.employeeId)
        assertNull(write { repository.findByNumber("NONE") }!!.employeeId)
        // Every read carries it, not only the number lookup.
        assertEquals(
            listOf(orderEmployee, billEmployee, dupEmployee, null),
            write { repository.active(null, 0) }.map { it.employeeId },
        )
        assertEquals(
            listOf(orderEmployee, billEmployee, dupEmployee, null),
            write { repository.searchByNumber("", null, 0) }.map { it.employeeId },
        )
        assertEquals(
            listOf(orderEmployee, billEmployee, dupEmployee, null),
            write { repository.createdBetween(t0, t0) }.map { it.employeeId },
        )
    }

    /**
     * `0.00` is out and `0.01` in: on SQLite a TEXT `'0.00'` compares greater than the number 0, so a
     * `remaining_value > 0` filter would let the empty voucher through.
     */
    @Test
    fun `active excludes a zero balance, a fully redeemed and an invalidated voucher`() {
        val cent = voucher("CENT", "10.00", "0.01")
        voucher("ZERO", "10.00", "0.00")
        voucher("FULL", "10.00", "0.00", fullyRedeemedAt = at(5))
        voucher("FULL-WITH-BALANCE", "10.00", "3.00", fullyRedeemedAt = at(5))
        voucher("INVALID", "10.00", "10.00", status = "INVALIDATED")
        val whole = voucher("WHOLE", "10.00")

        assertEquals(listOf(cent, whole), write { repository.active(null, 0) }.map { it.id })
    }

    /**
     * The first row is rewritten after the second is inserted, so a heap scan (PostgreSQL) would return
     * them reordered; SQLite scans by rowid, where this cannot reorder, and passes on the id order alone.
     */
    @Test
    fun `active pages by id`() {
        val first = voucher("A3")
        val second = voucher("A1")
        val third = voucher("A2")
        write { engine.driver.execute(null, "UPDATE voucher SET remaining_value = '40.00' WHERE id = $first", 0) }

        assertEquals(listOf(first, second, third), write { repository.active(null, 0) }.map { it.id })
        assertEquals(listOf(second), write { repository.active(1, 1) }.map { it.id })
        assertEquals(listOf(second, third), write { repository.active(null, 1) }.map { it.id })
        assertEquals(listOf(first, second), write { repository.active(2, 0) }.map { it.id })
    }

    @Test
    fun `searchByNumber is case-insensitive for ASCII and pages by id`() {
        val first = voucher("G2030-0002")
        val second = voucher("g2030-0001")
        voucher("H2031-0001")
        val fourth = voucher("XG2030-0003", "10.00", "0.00", status = "INVALIDATED")
        write { engine.driver.execute(null, "UPDATE voucher SET remaining_value = '40.00' WHERE id = $first", 0) }

        assertEquals(listOf(first, second, fourth), write { repository.searchByNumber("G2030", null, 0) }.map { it.id })
        assertEquals(listOf(first, second, fourth), write { repository.searchByNumber("g2030", null, 0) }.map { it.id })
        assertEquals(listOf(second), write { repository.searchByNumber("G2030", 1, 1) }.map { it.id })
        assertEquals(listOf(second, fourth), write { repository.searchByNumber("2030-", null, 1) }.map { it.id })
        assertTrue(write { repository.searchByNumber("nothing", null, 0) }.isEmpty())
    }

    @Test
    fun `createdBetween is inclusive and ordered by created_at, id`() {
        val start = at(10)
        val end = at(20)
        voucher("BEFORE", createdAt = LocalDateTime(2030, 1, 1, 10, 9, 59, 999_999_000))
        val late = voucher("LATE", createdAt = at(15))
        // Inserted after "LATE" with an earlier clock: created_at, not id, decides.
        val atStart = voucher("AT-START", createdAt = start)
        val atEnd = voucher("AT-END", createdAt = end)
        val sameAsLate = voucher("SAME-AS-LATE", createdAt = at(15))
        voucher("AFTER", createdAt = LocalDateTime(2030, 1, 1, 10, 20, 0, 1_000))
        write { engine.driver.execute(null, "UPDATE voucher SET remaining_value = '40.00' WHERE id = $late", 0) }

        assertEquals(listOf(atStart, late, sameAsLate, atEnd), write { repository.createdBetween(start, end) }.map { it.id })
    }

    /** The five seeds every leg sums. */
    protected fun seedStatisticsFixture() {
        voucher("A", "0.10", "0.10")
        voucher("B", "0.20", "0.00", fullyRedeemedAt = at(1))
        voucher("C", "50.00", "30.00")
        voucher("D", "25.00", "0.00", status = "INVALIDATED")
        voucher("E", "99999999.99", "99999999.99")
    }

    @Test
    fun `statistics sum exactly`() {
        seedStatisticsFixture()

        val stats = write { repository.statistics() }

        assertEquals(5, stats.totalVouchers)
        assertEquals(3, stats.activeVouchers)
        assertEquals(1, stats.fullyRedeemedVouchers)
        assertEquals(1, stats.invalidatedVouchers)
        assertEquals("100000075.29", stats.totalValueIssued)
        assertEquals("100000030.09", stats.totalValueRemaining)
        assertEquals("25.00", stats.totalValueInvalidated)
        assertEquals("20.20", stats.totalValueRedeemed)
    }

    @Test
    fun `statistics of an empty table are 0,00`() {
        val stats = write { repository.statistics() }

        assertEquals(0, stats.totalVouchers)
        assertEquals(0, stats.activeVouchers)
        assertEquals(0, stats.fullyRedeemedVouchers)
        assertEquals(0, stats.invalidatedVouchers)
        assertEquals("0.00", stats.totalValueIssued)
        assertEquals("0.00", stats.totalValueRemaining)
        assertEquals("0.00", stats.totalValueInvalidated)
        assertEquals("0.00", stats.totalValueRedeemed)
    }

    /** A hundred dimes and three hundred 0.07s: the classic sums a binary float gets wrong. */
    @Test
    fun `statistics stay exact over many small values`() {
        seedManySmallValues()

        val stats = write { repository.statistics() }

        assertEquals(400, stats.totalVouchers)
        assertEquals("31.00", stats.totalValueIssued)
        assertEquals("21.00", stats.totalValueRemaining)
        assertEquals("0.00", stats.totalValueInvalidated)
        assertEquals("10.00", stats.totalValueRedeemed)
    }

    /** 100 × 0.10 fully redeemed plus 300 × 0.07 untouched. */
    protected fun seedManySmallValues() {
        write {
            val driver = engine.driver
            repeat(100) { n ->
                EcrTestSeeds.voucher(driver, orderLine(), "DIME-$n", "0.10", "0.00", t0, fullyRedeemedAt = t0)
            }
            repeat(300) { n -> EcrTestSeeds.voucher(driver, orderLine(), "SEVEN-$n", "0.07", "0.07", t0) }
        }
    }

    @Test
    fun `invalidateIfUnused invalidates an untouched ACTIVE voucher`() {
        val id = voucher("UNUSED", "50.00")

        assertTrue(write { repository.invalidateIfUnused(id, "Storno: B7", VoucherInvalidationSource.BILL_STORNO) })

        val read = write { repository.findById(id) }!!
        assertEquals(VoucherStatus.INVALIDATED, read.status)
        assertEquals("Storno: B7", read.invalidationReason)
        assertEquals(VoucherInvalidationSource.BILL_STORNO, read.invalidationSource)
        assertEquals(t0, read.invalidatedAt)
        assertEquals("0.00", read.remainingValue.toPlainString())
        assertEquals("50.00", read.originalValue.toPlainString())
        assertNull(read.fullyRedeemedAt)
    }

    @Test
    fun `invalidateIfUnused leaves a partly spent or an invalidated voucher alone`() {
        val spent = voucher("SPENT", "50.00", "49.99")
        val gone = voucher("GONE", "50.00", "0.00", status = "INVALIDATED")
        val spentBefore = write { repository.findById(spent) }
        val goneBefore = write { repository.findById(gone) }

        assertFalse(write { repository.invalidateIfUnused(spent, "Order cancelled", VoucherInvalidationSource.ORDER_CANCELLED) })
        assertFalse(write { repository.invalidateIfUnused(gone, "Order cancelled", VoucherInvalidationSource.ORDER_CANCELLED) })
        assertFalse(write { repository.invalidateIfUnused(9_999, "Order cancelled", VoucherInvalidationSource.ORDER_CANCELLED) })

        assertEquals(spentBefore, write { repository.findById(spent) })
        assertEquals(goneBefore, write { repository.findById(gone) })
    }

    @Test
    fun `an already invalidated voucher is not invalidated twice`() {
        val id = voucher("TWICE", "20.00")
        assertTrue(write { repository.invalidateIfUnused(id, "first", VoucherInvalidationSource.BILL_STORNO) })

        assertFalse(write { repository.invalidateIfUnused(id, "second", VoucherInvalidationSource.ORDER_CANCELLED) })

        val read = write { repository.findById(id) }!!
        assertEquals("first", read.invalidationReason)
        assertEquals(VoucherInvalidationSource.BILL_STORNO, read.invalidationSource)
    }

    @Test
    fun `byOrderItemIds maps each item to its lowest-id voucher and ignores unknown items`() {
        val lineA = write { orderLine() }
        val lineB = write { orderLine() }
        val lineWithout = write { orderLine() }
        val (firstOfA, secondOfA, onlyOfB) =
            write {
                val driver = engine.driver
                Triple(
                    EcrTestSeeds.voucher(driver, lineA, "A-1", "10.00", "10.00", t0),
                    EcrTestSeeds.voucher(driver, lineA, "A-2", "10.00", "10.00", t0),
                    EcrTestSeeds.voucher(driver, lineB, "B-1", "10.00", "10.00", t0),
                )
            }
        // Rewrite the lowest row last, so a heap scan (PostgreSQL) returns it after its sibling.
        write { engine.driver.execute(null, "UPDATE voucher SET remaining_value = '9.00' WHERE id = $firstOfA", 0) }

        val found = write { repository.byOrderItemIds(listOf(lineB, lineA, lineWithout, 9_999)) }

        assertEquals(setOf(lineA, lineB), found.keys)
        assertEquals(firstOfA, found.getValue(lineA).id)
        assertEquals("9.00", found.getValue(lineA).remainingValue.toPlainString())
        assertEquals(onlyOfB, found.getValue(lineB).id)
        assertTrue(secondOfA > firstOfA)
        assertTrue(write { repository.byOrderItemIds(emptyList()) }.isEmpty())
    }

    @Test
    fun `byOrderItemIds chunks past 500 item ids, keeps each item's lowest-id voucher and item order`() {
        val lines = write { (1..1_001).map { orderLine() } }
        // Line i gets voucher n-i, so the voucher order runs against the item order of the chunks.
        val vouchers = write { lines.reversed().associateWith { EcrTestSeeds.voucher(engine.driver, it, "CK-$it", "10.00", "10.00", t0) } }
        val twice = lines.first()
        write { EcrTestSeeds.voucher(engine.driver, twice, "CK-SECOND", "10.00", "10.00", t0) }
        // Rewrite the lowest-id voucher of the item with two last, so a heap scan (PostgreSQL) returns it after its sibling.
        write { engine.driver.execute(null, "UPDATE voucher SET remaining_value = '9.00' WHERE id = ${vouchers.getValue(twice)}", 0) }

        val queries = AtomicInteger()
        val counting = VoucherRepositoryImpl(countingQueries(queries)) { t0 }

        val found = write { counting.byOrderItemIds(lines.reversed() + lines.take(3)) }

        assertEquals(3, queries.get(), "1001 distinct ids in chunks of 500")
        assertEquals(lines, found.keys.toList(), "every item once, in item order")
        assertEquals(lines.associateWith { vouchers.getValue(it) }, found.mapValues { it.value.id })
        assertEquals("9.00", found.getValue(twice).remainingValue.toPlainString())
        assertEquals(emptyMap(), write { counting.byOrderItemIds(emptyList()) })
        assertEquals(3, queries.get(), "an empty set runs no query")
    }

    /** [engine] with a driver that counts the queries it runs into [count]. */
    private fun countingQueries(count: AtomicInteger): DatabaseEngine {
        val real = engine.driver
        val driver =
            object : SqlDriver by real {
                override fun <R> executeQuery(
                    identifier: Int?,
                    sql: String,
                    mapper: (SqlCursor) -> QueryResult<R>,
                    parameters: Int,
                    binders: (SqlPreparedStatement.() -> Unit)?,
                ): QueryResult<R> {
                    count.incrementAndGet()
                    return real.executeQuery(identifier, sql, mapper, parameters, binders)
                }
            }
        return object : DatabaseEngine by engine {
            override val driver: SqlDriver = driver
        }
    }

    @Test
    fun `relinkOrderItem points the voucher at another line`() {
        val id = voucher("RELINK")
        val newLine = write { orderLine() }

        assertTrue(write { repository.relinkOrderItem(id, newLine) })

        assertEquals(newLine, write { repository.findById(id) }!!.orderItemId)
        assertEquals(id, write { repository.byOrderItemIds(listOf(newLine)) }.getValue(newLine).id)
        assertFalse(write { repository.relinkOrderItem(9_999, newLine) })
    }

    @Test
    fun `remainingValuesOf returns each voucher's balance at its column scale`() {
        val full = voucher("RV-1", original = "50.00")
        val spent = voucher("RV-2", original = "30.00", remaining = "12.50")

        val balances = write { repository.remainingValuesOf(listOf(spent, full, spent + 1000)) }
        assertEquals(mapOf(full to "50.00", spent to "12.50"), balances.mapValues { it.value.toPlainString() })
        assertEquals(emptyMap(), write { repository.remainingValuesOf(emptyList()) })
    }

    /** The repository the Z-Bon closing cases run against: the record implementation, unless a leg swaps in another. */
    protected open fun closingRepository(engine: DatabaseEngine): VoucherRepository = VoucherRepositoryImpl(engine) { t0 }

    /** Every column of voucher [id] but `zbon_id`, as text. */
    private fun voucherRow(id: Long) = EcrTestRows.columns(engine.driver, "voucher", "id", id, VOUCHER_COLUMNS_BUT_ZBON)

    private fun putInZBon(
        id: Long,
        zBon: Long,
    ) = engine.driver.execute(null, "UPDATE voucher SET zbon_id = ? WHERE id = ?", 2) {
        bindLong(0, zBon)
        bindLong(1, id)
    }

    @Test
    fun `closing unclosedIdsCreatedIn is strict on both ends and skips closed vouchers, by id`() {
        val start = at(10)
        val end = at(20)
        val late = voucher("CW-1", createdAt = LocalDateTime(2030, 1, 1, 10, 19, 59, 999_999_000))
        voucher("CW-2", createdAt = start)
        val early = voucher("CW-3", createdAt = LocalDateTime(2030, 1, 1, 10, 10, 0, 1_000))
        voucher("CW-4", createdAt = end)
        val closed = voucher("CW-5", createdAt = at(15))
        val middle = voucher("CW-6", createdAt = at(15))
        write {
            putInZBon(closed, EcrTestSeeds.zbon(engine.driver))
            // Rewrites the first voucher last, so on PostgreSQL its row moves behind the others in a heap scan.
            engine.driver.execute(null, "UPDATE voucher SET status = status WHERE id = ?", 1) { bindLong(0, late) }
        }

        assertEquals(listOf(late, early, middle), write { closingRepository(engine).unclosedIdsCreatedIn(start, end) })
    }

    @Test
    fun `closing byZBon returns the closing's vouchers by id`() {
        val second = voucher("BZ-1")
        val first = voucher("BZ-2")
        val elsewhere = voucher("BZ-3")
        voucher("BZ-4")
        val zBon =
            write {
                val zBon = EcrTestSeeds.zbon(engine.driver)
                putInZBon(second, zBon)
                putInZBon(first, zBon)
                putInZBon(elsewhere, EcrTestSeeds.zbon(engine.driver))
                engine.driver.execute(null, "UPDATE voucher SET status = status WHERE id = ?", 1) { bindLong(0, second) }
                zBon
            }

        val read = write { closingRepository(engine).byZBon(zBon) }

        assertEquals(listOf(second, first), read.map { it.id })
        assertEquals(listOf(second, first).map { write { repository.findById(it) } }, read, "whole records, the issuing employee included")
        assertEquals(emptyList(), write { closingRepository(engine).byZBon(zBon + 1000) })
    }

    @Test
    fun `closing stampZBon writes only zbon_id and only the given ids`() {
        val vouchers = listOf(voucher("ST-1"), voucher("ST-2"), voucher("ST-3"))
        val zBon = write { EcrTestSeeds.zbon(engine.driver) }
        val before = write { vouchers.associateWith(::voucherRow) }
        val closing = closingRepository(engine)

        assertEquals(2, write { closing.stampZBon(listOf(vouchers[2], vouchers[0], vouchers[2], vouchers[2] + 1000), zBon) })

        write {
            assertEquals(listOf(zBon, null, zBon), vouchers.map { EcrTestRows.zBonId(engine.driver, "voucher", "id", it) })
            vouchers.forEach { assertEquals(before[it], voucherRow(it), "voucher $it: no other column changed") }
        }
        assertEquals(0, write { closing.stampZBon(emptyList(), zBon) })
    }

    @Test
    fun `closing stampZBon chunks past 500 ids`() {
        val (vouchers, zBon) =
            write {
                val line = orderLine()
                (1..1_001).map { EcrTestSeeds.voucher(engine.driver, line, "CH-$it", "10.00", "10.00", t0) } to EcrTestSeeds.zbon(engine.driver)
            }
        val other = voucher("CH-OTHER")

        assertEquals(1_001, write { closingRepository(engine).stampZBon(vouchers.reversed() + vouchers.take(3), zBon) })

        assertEquals(1_001L, write { EcrTestRows.countInZBon(engine.driver, "voucher", zBon) })
        assertNull(write { EcrTestRows.zBonId(engine.driver, "voucher", "id", other) })
    }

    private companion object {
        val VOUCHER_COLUMNS_BUT_ZBON =
            listOf(
                "order_item_id",
                "voucher_number",
                "original_value",
                "remaining_value",
                "created_at",
                "fully_redeemed_at",
                "status",
                "invalidation_reason",
                "invalidated_at",
                "invalidation_source",
            )
    }
}
