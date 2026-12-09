package org.example.project.features.order

import kotlinx.coroutines.runBlocking
import kotlinx.datetime.LocalDateTime
import org.example.project.core.domain.enums.order.OrderStatus
import org.example.project.core.domain.enums.tse.TseSigningStatus
import org.example.project.db.DatabaseEngine
import org.example.project.db.DbErrorKind
import org.example.project.db.EcrTestRows
import org.example.project.db.EcrTestSeeds
import org.example.project.db.adapters.LocalDateTimeTextAdapter
import org.example.project.features.order.data.repository.OrderRepositoryImpl
import org.example.project.features.order.domain.models.OrderRecord
import org.example.project.features.order.domain.repository.OrderRepository
import org.example.project.money.Decimal
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import java.util.UUID
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Behaviour [OrderRepositoryImpl] must show on every engine; each call runs in the engine's write transaction.
 * The order case updates the first order after the others are inserted, so on PostgreSQL its row moves behind
 * them in a heap scan and only the ORDER BY can put the list right.
 */
abstract class OrderRepositoryContract {
    abstract fun newEngine(): DatabaseEngine

    /** Cleanup that must run once the engine is closed (deleting a database file). */
    protected open fun afterEngineClosed() = Unit

    protected lateinit var engine: DatabaseEngine
    private lateinit var repository: OrderRepositoryImpl

    @BeforeEach
    fun setUpContract() {
        engine = newEngine()
        repository = OrderRepositoryImpl(engine) { NOW }
    }

    @AfterEach
    fun closeEngine() {
        engine.close()
        afterEngineClosed()
    }

    private fun <T> write(block: () -> T): T = runBlocking { engine.transactor.run(write = true, block = block) }

    @Test
    fun `bySession returns every field ordered by id`() {
        val seeded =
            write {
                val driver = engine.driver
                val locationType = EcrTestSeeds.locationType(driver)
                val waiter = EcrTestSeeds.employee(driver, UUID.randomUUID())
                val cashier = EcrTestSeeds.employee(driver, UUID.randomUUID())
                val table = EcrTestSeeds.rTable(driver, locationType, number = "T-42")
                val session = EcrTestSeeds.tableSession(driver, table, waiter)
                val other = EcrTestSeeds.tableSession(driver, EcrTestSeeds.rTable(driver, locationType), waiter)
                val first = EcrTestSeeds.order(driver, session, waiter, orderNumber = "ORD-1", total = "16.9000")
                val second = EcrTestSeeds.order(driver, session, cashier, orderNumber = "ORD-2", status = "CANCELLED")
                EcrTestSeeds.order(driver, other, waiter)
                driver.execute(null, "INSERT INTO tse_transaction(id) VALUES (?)", 1) { bindLong(0, 77) }
                driver.execute(null, "INSERT INTO terminals(id) VALUES (?)", 1) { bindLong(0, 5) }
                driver.execute(
                    null,
                    "UPDATE t_order SET tse_transaction_id = ?, terminal_id = ?, tse_signing_status = ?, is_training = ?, " +
                        "order_time = ? WHERE id = ?",
                    6,
                ) {
                    bindLong(0, 77)
                    bindLong(1, 5)
                    bindString(2, "SIGNED")
                    bindBoolean(3, true)
                    bindString(4, "2030-01-02T09:30:15.000000")
                    bindLong(5, first)
                }
                Seeded(session, waiter, cashier, first, second)
            }

        val orders = write { repository.bySession(seeded.session) }

        assertEquals(
            listOf(
                OrderRecord(
                    id = seeded.first,
                    orderNumber = "ORD-1",
                    employeeId = seeded.waiter,
                    tableSessionId = seeded.session,
                    tableNumber = "T-42",
                    orderStatus = OrderStatus.CONFIRMED,
                    orderTime = LocalDateTime(2030, 1, 2, 9, 30, 15),
                    orderTotal = Decimal.parse("16.9000"),
                    tseTransactionId = 77,
                    tseSigningStatus = TseSigningStatus.SIGNED,
                    isTraining = true,
                    terminalId = 5,
                    zBonId = null,
                ),
                OrderRecord(
                    id = seeded.second,
                    orderNumber = "ORD-2",
                    employeeId = seeded.cashier,
                    tableSessionId = seeded.session,
                    tableNumber = "T-42",
                    orderStatus = OrderStatus.CANCELLED,
                    orderTime = LocalDateTime(2030, 1, 1, 0, 0),
                    orderTotal = Decimal.parse("0.0000"),
                    tseTransactionId = null,
                    tseSigningStatus = TseSigningStatus.PENDING,
                    isTraining = false,
                    terminalId = null,
                    zBonId = null,
                ),
            ),
            orders,
        )
        assertEquals("16.9000", orders.first().orderTotal.toPlainString())
        assertEquals(emptyList(), write { repository.bySession(seeded.session + 1000) })
    }

    @Test
    fun `countBySession counts the orders of the session only`() {
        val (session, other) =
            write {
                val driver = engine.driver
                val locationType = EcrTestSeeds.locationType(driver)
                val waiter = EcrTestSeeds.employee(driver, UUID.randomUUID())
                val first = EcrTestSeeds.tableSession(driver, EcrTestSeeds.rTable(driver, locationType), waiter)
                val second = EcrTestSeeds.tableSession(driver, EcrTestSeeds.rTable(driver, locationType), waiter)
                EcrTestSeeds.order(driver, first, waiter, orderNumber = "CNT-1")
                EcrTestSeeds.order(driver, first, waiter, orderNumber = "CNT-2")
                EcrTestSeeds.order(driver, second, waiter, orderNumber = "CNT-3")
                first to second
            }

        assertEquals(2L, write { repository.countBySession(session) })
        assertEquals(1L, write { repository.countBySession(other) })
        assertEquals(0L, write { repository.countBySession(session + 1000) })
    }

    /** A table session and a till to place orders on; returns (session, employee, terminal). */
    private fun orderTarget(): Triple<Long, UUID, Long> =
        write {
            val driver = engine.driver
            val employee = EcrTestSeeds.employee(driver, UUID.randomUUID())
            val session = EcrTestSeeds.tableSession(driver, EcrTestSeeds.rTable(driver, EcrTestSeeds.locationType(driver), number = "T-7"), employee)
            driver.execute(null, "INSERT INTO terminals(id) VALUES (?)", 1) { bindLong(0, 9) }
            Triple(session, employee, 9L)
        }

    @Test
    fun `insert then confirm reads every field`() {
        val (session, employee, terminal) = orderTarget()

        val id =
            write {
                val id = repository.insert("ORD-20301102-7", employee, session, isTraining = true, terminalId = terminal)
                assertEquals(OrderStatus.DRAFT, repository.findById(id)?.orderStatus, "a new order is a DRAFT")
                assertEquals("0.0000", repository.findById(id)?.orderTotal?.toPlainString(), "with a total of 0 at the column scale")
                assertTrue(repository.confirm(id, Decimal.parse("78.05")))
                id
            }

        val expected =
            OrderRecord(
                id = id,
                orderNumber = "ORD-20301102-7",
                employeeId = employee,
                tableSessionId = session,
                tableNumber = "T-7",
                orderStatus = OrderStatus.CONFIRMED,
                orderTime = NOW,
                orderTotal = Decimal.parse("78.0500"),
                tseTransactionId = null,
                tseSigningStatus = TseSigningStatus.PENDING,
                isTraining = true,
                terminalId = terminal,
                zBonId = null,
            )
        val stored = write { repository.findById(id) }
        assertEquals(expected, stored)
        assertEquals("78.0500", stored!!.orderTotal.toPlainString(), "the total is stored at the column scale")
        assertEquals(listOf(expected), write { repository.bySession(session) })
        assertNull(write { repository.findById(id + 1000) })
        assertEquals(false, write { repository.confirm(id + 1000, Decimal.ZERO) }, "an unknown order changes nothing")
    }

    @Test
    fun `a duplicate order number is a UNIQUE_VIOLATION`() {
        val (session, employee, terminal) = orderTarget()
        write { repository.insert("ORD-20301102-8", employee, session, isTraining = false, terminalId = terminal) }

        val failure = assertFailsWith<Throwable> { write { repository.insert("ORD-20301102-8", employee, session, isTraining = false, terminalId = terminal) } }

        assertEquals(DbErrorKind.UNIQUE_VIOLATION, engine.errors.kindOf(failure))
    }

    @Test
    fun `recordSigning with a null transaction keeps the column`() {
        val (session, employee, terminal) = orderTarget()
        val id = write { repository.insert("ORD-20301102-9", employee, session, isTraining = false, terminalId = terminal) }
        write { engine.driver.execute(null, "INSERT INTO tse_transaction(id) VALUES (?)", 1) { bindLong(0, 55) } }

        assertTrue(write { repository.recordSigning(id, 55, TseSigningStatus.FAILED) })
        assertEquals(55L to TseSigningStatus.FAILED, write { repository.findById(id)!!.let { it.tseTransactionId to it.tseSigningStatus } })

        assertTrue(write { repository.recordSigning(id, null, TseSigningStatus.SIGNED) })
        val relinked = write { repository.findById(id)!! }
        assertEquals(55L to TseSigningStatus.SIGNED, relinked.tseTransactionId to relinked.tseSigningStatus, "a null id leaves the link")

        assertTrue(write { repository.setStatus(id, OrderStatus.CANCELLED) })
        assertEquals(OrderStatus.CANCELLED, write { repository.findById(id)!!.orderStatus })
        assertEquals(false, write { repository.recordSigning(id + 1000, null, TseSigningStatus.SIGNED) })
        assertEquals(false, write { repository.setStatus(id + 1000, OrderStatus.CANCELLED) })
    }

    private data class Seeded(
        val session: Long,
        val waiter: UUID,
        val cashier: UUID,
        val first: Long,
        val second: Long,
    )

    private companion object {
        val ORDER_COLUMNS_BUT_ZBON =
            listOf(
                "order_number",
                "employee_id",
                "table_session_id",
                "order_status",
                "order_time",
                "order_total",
                "tse_transaction_id",
                "tse_signing_status",
                "is_training",
                "terminal_id",
            )

        /** The clock the repository's writes stamp with (`order_time`). */
        val NOW = LocalDateTime(2030, 11, 2, 18, 45, 12)
    }

    @Test
    fun `bySessions returns the orders of every given session by id`() {
        val (first, second, other) =
            write {
                val driver = engine.driver
                val locationType = EcrTestSeeds.locationType(driver)
                val waiter = EcrTestSeeds.employee(driver, UUID.randomUUID())
                val a = EcrTestSeeds.tableSession(driver, EcrTestSeeds.rTable(driver, locationType), waiter)
                val b = EcrTestSeeds.tableSession(driver, EcrTestSeeds.rTable(driver, locationType), waiter)
                val c = EcrTestSeeds.tableSession(driver, EcrTestSeeds.rTable(driver, locationType), waiter)
                val orders = listOf(EcrTestSeeds.order(driver, b, waiter), EcrTestSeeds.order(driver, a, waiter), EcrTestSeeds.order(driver, c, waiter))
                // Rewrites the first order, so a PostgreSQL heap scan returns it last.
                driver.execute(null, "UPDATE t_order SET order_total = order_total WHERE id = ?", 1) { bindLong(0, orders[0]) }
                Triple(a to orders[1], b to orders[0], c)
            }

        assertEquals(
            listOf(second.second, first.second),
            write { repository.bySessions(listOf(first.first, second.first, first.first)).map { it.id } },
        )
        assertEquals(listOf(first.first), write { repository.bySessions(listOf(first.first)).map { it.tableSessionId } })
        assertEquals(emptyList(), write { repository.bySessions(listOf(other + 1000)) })
        assertEquals(emptyList(), write { repository.bySessions(emptyList()) })
    }

    @Test
    fun `pending signing on a terminal`() {
        val signedOn5 =
            write {
                val driver = engine.driver
                val waiter = EcrTestSeeds.employee(driver, UUID.randomUUID())
                val session = EcrTestSeeds.tableSession(driver, EcrTestSeeds.rTable(driver, EcrTestSeeds.locationType(driver)), waiter)
                listOf(5L, 6L, 7L, 8L).forEach { id -> driver.execute(null, "INSERT INTO terminals(id) VALUES (?)", 1) { bindLong(0, id) } }
                val orders =
                    listOf(
                        TseSigningStatus.PENDING to 6L,
                        TseSigningStatus.PENDING to null,
                        TseSigningStatus.FAILED to 7L,
                        TseSigningStatus.QUEUED to 8L,
                        TseSigningStatus.SIGNED to 5L,
                    ).map { (status, terminal) ->
                        val id = EcrTestSeeds.order(driver, session, waiter)
                        driver.execute(null, "UPDATE t_order SET tse_signing_status = ?, terminal_id = ? WHERE id = ?", 3) {
                            bindString(0, status.name)
                            bindLong(1, terminal)
                            bindLong(2, id)
                        }
                        id
                    }
                orders.last()
            }

        assertEquals(false, write { repository.hasPendingSigningOnTerminal(5) }, "SIGNED only")
        assertEquals(true, write { repository.hasPendingSigningOnTerminal(6) })
        assertEquals(false, write { repository.hasPendingSigningOnTerminal(7) }, "FAILED is not PENDING")
        assertEquals(false, write { repository.hasPendingSigningOnTerminal(8) }, "QUEUED is not PENDING")
        assertEquals(false, write { repository.hasPendingSigningOnTerminal(999) })
        write { engine.driver.execute(null, "UPDATE t_order SET tse_signing_status = 'PENDING' WHERE id = ?", 1) { bindLong(0, signedOn5) } }
        assertEquals(true, write { repository.hasPendingSigningOnTerminal(5) })
    }

    /** The repository the Z-Bon closing cases run against: the record implementation, unless a leg swaps in another. */
    protected open fun closingRepository(engine: DatabaseEngine): OrderRepository = OrderRepositoryImpl(engine)

    /** A session on a fresh table and the employee who owns it. */
    private fun closingSession(): Pair<Long, UUID> =
        write {
            val driver = engine.driver
            val employee = EcrTestSeeds.employee(driver, UUID.randomUUID())
            EcrTestSeeds.tableSession(driver, EcrTestSeeds.rTable(driver, EcrTestSeeds.locationType(driver)), employee) to employee
        }

    /** Every column of order [id] but `zbon_id`, as text. */
    private fun orderRow(id: Long) = EcrTestRows.columns(engine.driver, "t_order", "id", id, ORDER_COLUMNS_BUT_ZBON)

    @Test
    fun `closing unlinkedIdsUpTo is inclusive on end, keeps training and older orders, skips closed, by id`() {
        val (session, employee) = closingSession()
        val end = LocalDateTime(2030, 11, 2, 22, 0)
        val ids =
            write {
                val driver = engine.driver
                val zBon = EcrTestSeeds.zbon(driver)
                val orders = (1..5).map { EcrTestSeeds.order(driver, session, employee) }
                val times =
                    listOf(
                        end,
                        LocalDateTime(2030, 11, 2, 22, 0, 0, 1_000),
                        LocalDateTime(2030, 10, 1, 8, 0),
                        LocalDateTime(2030, 11, 2, 12, 0),
                        LocalDateTime(2030, 11, 2, 11, 0),
                    )
                orders.zip(times).forEach { (id, time) ->
                    driver.execute(null, "UPDATE t_order SET order_time = ? WHERE id = ?", 2) {
                        bindString(0, LocalDateTimeTextAdapter.encode(time))
                        bindLong(1, id)
                    }
                }
                driver.execute(null, "UPDATE t_order SET is_training = ? WHERE id = ?", 2) {
                    bindBoolean(0, true)
                    bindLong(1, orders[3])
                }
                driver.execute(null, "UPDATE t_order SET zbon_id = ? WHERE id = ?", 2) {
                    bindLong(0, zBon)
                    bindLong(1, orders[4])
                }
                // Rewrites the first order last, so on PostgreSQL its row moves behind the others in a heap scan.
                driver.execute(null, "UPDATE t_order SET order_total = ? WHERE id = ?", 2) {
                    bindString(0, "1.0000")
                    bindLong(1, orders[0])
                }
                orders
            }

        assertEquals(listOf(ids[0], ids[2], ids[3]), write { closingRepository(engine).unlinkedIdsUpTo(end) })
    }

    @Test
    fun `closing stampZBon writes only zbon_id and only the given ids`() {
        val (session, employee) = closingSession()
        val (orders, zBon) = write { (1..3).map { EcrTestSeeds.order(engine.driver, session, employee) } to EcrTestSeeds.zbon(engine.driver) }
        val before = write { orders.associateWith(::orderRow) }
        val closing = closingRepository(engine)

        assertEquals(2, write { closing.stampZBon(listOf(orders[2], orders[0], orders[2], orders[2] + 1000), zBon) })

        write {
            assertEquals(listOf(zBon, null, zBon), orders.map { EcrTestRows.zBonId(engine.driver, "t_order", "id", it) })
            orders.forEach { assertEquals(before[it], orderRow(it), "order $it: no other column changed") }
        }
        assertEquals(0, write { closing.stampZBon(emptyList(), zBon) })
    }

    @Test
    fun `closing stampZBon chunks past 500 ids`() {
        val (session, employee) = closingSession()
        val (orders, zBon) = write { (1..1_001).map { EcrTestSeeds.order(engine.driver, session, employee) } to EcrTestSeeds.zbon(engine.driver) }
        val other = write { EcrTestSeeds.order(engine.driver, session, employee) }

        assertEquals(1_001, write { closingRepository(engine).stampZBon(orders.reversed() + orders.take(3), zBon) })

        assertEquals(1_001L, write { EcrTestRows.countInZBon(engine.driver, "t_order", zBon) })
        assertNull(write { EcrTestRows.zBonId(engine.driver, "t_order", "id", other) })
    }

    /** The repository the DSFinV-K export cases run against: the record implementation, unless a leg swaps in another. */
    protected open fun exportRepository(engine: DatabaseEngine): OrderRepository = OrderRepositoryImpl(engine)

    /** Sets order [id]'s `order_time`. */
    private fun placeAt(
        id: Long,
        time: LocalDateTime,
    ) = engine.driver.execute(null, "UPDATE t_order SET order_time = ? WHERE id = ?", 2) {
        bindString(0, LocalDateTimeTextAdapter.encode(time))
        bindLong(1, id)
    }

    /** Sets order [id]'s `zbon_id`. */
    private fun putInZBon(
        id: Long,
        zBon: Long?,
    ) = engine.driver.execute(null, "UPDATE t_order SET zbon_id = ? WHERE id = ?", 2) {
        bindLong(0, zBon)
        bindLong(1, id)
    }

    /** Rewrites order [id], so a PostgreSQL heap scan meets its row after the others. */
    private fun touch(id: Long) =
        engine.driver.execute(null, "UPDATE t_order SET order_total = ? WHERE id = ?", 2) {
            bindString(0, "2.0000")
            bindLong(1, id)
        }

    @Test
    fun `export byZBons returns the orders of the given closings by id, with their closing`() {
        val (session, employee) = closingSession()
        val (closings, orders) =
            write {
                val driver = engine.driver
                val closings = (1..3).map { EcrTestSeeds.zbon(driver) }
                val orders = (1..5).map { EcrTestSeeds.order(driver, session, employee) }
                listOf(closings[1], closings[0], null, closings[2], closings[1]).zip(orders).forEach { (zBon, id) -> putInZBon(id, zBon) }
                touch(orders[0])
                closings to orders
            }

        val found = write { exportRepository(engine).byZBons(listOf(closings[1], closings[0], closings[1], closings[2] + 1000)) }

        assertEquals(listOf(orders[0], orders[1], orders[4]), found.map { it.id })
        assertEquals(listOf(closings[1], closings[0], closings[1]), found.map { it.zBonId }, "the closing round-trips")
        assertEquals(found, write { found.map { repository.findById(it.id) } }, "whole records")
        assertNull(write { repository.findById(orders[2]) }!!.zBonId, "an order in no closing")
        assertEquals(emptyList(), write { exportRepository(engine).byZBons(emptyList()) })
    }

    @Test
    fun `export unlinkedBetween is inclusive at both ends, skips linked orders, keeps training, by id`() {
        val (session, employee) = closingSession()
        val start = LocalDateTime(2030, 11, 2, 10, 0)
        val end = LocalDateTime(2030, 11, 2, 22, 0)
        val orders =
            write {
                val driver = engine.driver
                val zBon = EcrTestSeeds.zbon(driver)
                val orders = (1..7).map { EcrTestSeeds.order(driver, session, employee) }
                val times =
                    listOf(
                        end, // 0: on the end bound
                        LocalDateTime(2030, 11, 2, 22, 0, 0, 1_000), // 1: just after the end
                        LocalDateTime(2030, 11, 2, 15, 0), // 2: inside, linked to a closing
                        LocalDateTime(2030, 11, 2, 12, 0), // 3: inside, training
                        start, // 4: on the start bound
                        LocalDateTime(2030, 11, 2, 9, 59, 59, 999_999_000), // 5: just before the start
                        LocalDateTime(2030, 11, 2, 11, 0), // 6: inside
                    )
                orders.zip(times).forEach { (id, time) -> placeAt(id, time) }
                putInZBon(orders[2], zBon)
                driver.execute(null, "UPDATE t_order SET is_training = ? WHERE id = ?", 2) {
                    bindBoolean(0, true)
                    bindLong(1, orders[3])
                }
                touch(orders[0])
                orders
            }

        val found = write { exportRepository(engine).unlinkedBetween(start, end) }

        assertEquals(listOf(orders[0], orders[3], orders[4], orders[6]), found.map { it.id }, "both bounds in, linked out, training kept, by id")
        assertEquals(found, write { found.map { repository.findById(it.id) } }, "whole records")
        assertEquals(emptyList(), write { exportRepository(engine).unlinkedBetween(end, start) })
    }

    @Test
    fun `export byIds returns the existing orders by id, past 500 ids`() {
        val (session, employee) = closingSession()
        val orders =
            write {
                val orders = (1..1_001).map { EcrTestSeeds.order(engine.driver, session, employee) }
                touch(orders[0])
                orders
            }

        val found = write { exportRepository(engine).byIds(orders.reversed() + orders.take(2) + (orders.last() + 1000)) }

        assertEquals(orders, found.map { it.id }, "unknown ids left out, repeated ids once, id order across chunks")
        assertEquals(write { repository.findById(orders[0]) }, found.first(), "whole records")
        assertEquals(emptyList(), write { exportRepository(engine).byIds(emptyList()) })
    }

    @Test
    fun `export byZBons chunks past 500 closing ids and keeps id order across chunks`() {
        val (session, employee) = closingSession()
        val (closings, orders) =
            write {
                val driver = engine.driver
                val closings = (1..1_001).map { EcrTestSeeds.zbon(driver) }
                val orders = (1..1_001).map { EcrTestSeeds.order(driver, session, employee) }
                orders.zip(closings.reversed()).forEach { (id, zBon) -> putInZBon(id, zBon) }
                EcrTestSeeds.order(driver, session, employee)
                closings to orders
            }

        assertEquals(orders, write { exportRepository(engine).byZBons(closings) }.map { it.id })
    }
}
