package org.example.project.features.order

import app.cash.sqldelight.db.QueryResult
import app.cash.sqldelight.db.SqlCursor
import app.cash.sqldelight.db.SqlDriver
import app.cash.sqldelight.db.SqlPreparedStatement
import kotlinx.coroutines.runBlocking
import org.example.project.core.domain.enums.order.ItemStatus
import org.example.project.core.domain.enums.product.ProductType
import org.example.project.db.DatabaseEngine
import org.example.project.db.EcrTestSeeds
import org.example.project.features.order.data.repository.OrderItemRepositoryImpl
import org.example.project.features.order.domain.models.ItemExtraRecord
import org.example.project.features.order.domain.models.NewItemExtra
import org.example.project.features.order.domain.models.NewOrderItem
import org.example.project.features.order.domain.models.OrderItemRecord
import org.example.project.money.Decimal
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import java.util.UUID
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.assertEquals
import kotlin.test.assertNull

/**
 * Behaviour [OrderItemRepositoryImpl] must show on every engine; each call runs in the engine's write
 * transaction. The order cases update the first row after the others are inserted, so on PostgreSQL its row
 * moves behind them in a heap scan and only the ORDER BY can put the list right.
 */
abstract class OrderItemRepositoryContract {
    abstract fun newEngine(): DatabaseEngine

    /** Cleanup that must run once the engine is closed (deleting a database file). */
    protected open fun afterEngineClosed() = Unit

    protected lateinit var engine: DatabaseEngine
    private lateinit var repository: OrderItemRepositoryImpl

    private lateinit var employee: UUID
    private var session = 0L
    private var otherSession = 0L
    private var product = 0L
    private val vat = "V19"

    @BeforeEach
    fun setUpContract() {
        engine = newEngine()
        repository = OrderItemRepositoryImpl(engine)
        write {
            val driver = engine.driver
            val locationType = EcrTestSeeds.locationType(driver)
            employee = EcrTestSeeds.employee(driver, UUID.randomUUID())
            session = EcrTestSeeds.tableSession(driver, EcrTestSeeds.rTable(driver, locationType), employee)
            otherSession = EcrTestSeeds.tableSession(driver, EcrTestSeeds.rTable(driver, locationType), employee)
            product = EcrTestSeeds.product(driver, EcrTestSeeds.productCategory(driver))
            EcrTestSeeds.vat(driver, vat, vatClass = "Normal", rate = "0.1900")
        }
    }

    @AfterEach
    fun closeEngine() {
        engine.close()
        afterEngineClosed()
    }

    private fun <T> write(block: () -> T): T = runBlocking { engine.transactor.run(write = true, block = block) }

    private fun line(
        status: String = "OPEN",
        sessionId: Long = session,
    ): Long = write { EcrTestSeeds.orderItem(engine.driver, sessionId, product, vat, itemStatus = status) }

    /** Moves line [id] behind the others in a PostgreSQL heap scan (an update writes a new row version). */
    private fun touch(id: Long) =
        write {
            engine.driver.execute(null, "UPDATE t_order_item SET side_notes = 'touched' WHERE id = ?", 1) { bindLong(0, id) }
        }

    @Test
    fun `findById returns every field with product and VAT`() {
        val (order, bill, id) =
            write {
                val driver = engine.driver
                driver.execute(null, "UPDATE product SET en_name = 'Beer', ch_name = 'Pijiu' WHERE id = ?", 1) { bindLong(0, product) }
                val order = EcrTestSeeds.order(driver, session, employee)
                val bill = EcrTestSeeds.bill(driver, session, employee)
                val id =
                    EcrTestSeeds.orderItem(
                        driver,
                        session,
                        product,
                        vat,
                        ordersId = order,
                        billId = bill,
                        duplicatedFromBillId = bill,
                        finalPrice = "14.3700",
                        itemStatus = "PAID",
                        unitPrice = "16.9000",
                        discount = "0.85",
                        customPrice = true,
                        takeAway = true,
                        transferred = true,
                        sideNotes = "no onions",
                    )
                Triple(order, bill, id)
            }
        val number = write { productNumber() }

        val record = write { repository.findById(id) }

        assertEquals(
            OrderItemRecord(
                id = id,
                orderId = order,
                sessionId = session,
                billId = bill,
                productId = product,
                productNumber = number,
                productName = number,
                productEnName = "Beer",
                productChName = "Pijiu",
                productType = ProductType.FOOD,
                unitPrice = Decimal.parse("16.9000"),
                finalPrice = Decimal.parse("14.3700"),
                itemStatus = ItemStatus.PAID,
                vatId = vat,
                vatClass = "Normal",
                vatRate = Decimal.parse("0.1900"),
                discount = Decimal.parse("0.85"),
                customPrice = true,
                takeAway = true,
                transferred = true,
                sideNotes = "no onions",
                duplicatedFromBillId = bill,
            ),
            record,
        )
        // Decimal equality ignores the scale; the money keeps the column's.
        assertEquals(
            listOf("16.9000", "14.3700", "0.85", "0.1900"),
            record!!
                .let {
                    listOf(it.unitPrice, it.finalPrice, it.discount, it.vatRate)
                }.map { it.toPlainString() },
        )
        assertNull(write { repository.findById(id + 1000) })
    }

    @Test
    fun `bySession filters status and orders by id`() {
        val a = line()
        val b = line(status = "CANCELLED")
        val c = line()
        line(sessionId = otherSession)
        touch(a)

        assertEquals(listOf(a, b, c), write { repository.bySession(session, null) }.map { it.id })
        assertEquals(listOf(a, c), write { repository.bySession(session, ItemStatus.OPEN) }.map { it.id })
        assertEquals(listOf(b), write { repository.bySession(session, ItemStatus.CANCELLED) }.map { it.id })
        assertEquals(emptyList(), write { repository.bySession(session, ItemStatus.PAID) })
    }

    @Test
    fun `countBySession counts every line of the session whatever its status`() {
        line()
        line(status = "CANCELLED")
        line(status = "PAID")
        line(sessionId = otherSession)

        assertEquals(3L, write { repository.countBySession(session) })
        assertEquals(1L, write { repository.countBySession(otherSession) })
        assertEquals(0L, write { repository.countBySession(session + 1000) })
    }

    @Test
    fun `findByIds returns the known lines by id`() {
        val a = line()
        val b = line()
        touch(a)

        assertEquals(listOf(a, b), write { repository.findByIds(listOf(b, a + 1000, a, b)) }.map { it.id })
    }

    @Test
    fun `byOrders returns the lines of the orders on any session, by id`() {
        val (first, second, other) =
            write {
                val driver = engine.driver
                Triple(
                    EcrTestSeeds.order(driver, session, employee),
                    EcrTestSeeds.order(driver, session, employee),
                    EcrTestSeeds.order(driver, session, employee),
                )
            }

        fun placed(
            order: Long,
            sessionId: Long = session,
        ) = write { EcrTestSeeds.orderItem(engine.driver, sessionId, product, vat, ordersId = order) }
        val a = placed(first)
        val moved = placed(second, sessionId = otherSession)
        val c = placed(first)
        placed(other)
        line()
        touch(a)

        val lines = write { repository.byOrders(listOf(second, first, second)) }

        assertEquals(listOf(a, moved, c), lines.map { it.id })
        assertEquals(listOf(first, second, first), lines.map { it.orderId })
        assertEquals(otherSession, lines[1].sessionId)
    }

    @Test
    fun `moveToSession moves only the named lines and sets transferred`() {
        val a = line()
        val b = line()
        val stays = line()
        val wasTransferred =
            write { EcrTestSeeds.orderItem(engine.driver, session, product, vat, transferred = true) }

        assertEquals(2, write { repository.moveToSession(listOf(b, a, b), otherSession, transferred = true) })
        assertEquals(1, write { repository.moveToSession(listOf(wasTransferred), otherSession, transferred = false) })
        assertEquals(0, write { repository.moveToSession(emptyList(), otherSession, transferred = true) })

        val byId = write { repository.findByIds(listOf(a, b, stays, wasTransferred)) }.associateBy { it.id }
        assertEquals(
            mapOf(a to (otherSession to true), b to (otherSession to true), stays to (session to false), wasTransferred to (otherSession to true)),
            byId.mapValues { (_, it) -> it.sessionId to it.transferred },
            "the named lines moved and are marked transferred; false leaves the flag as it was",
        )
    }

    @Test
    fun `setStatus counts rows and changes only the named lines`() {
        val a = line()
        val b = line()
        val stays = line()

        assertEquals(2, write { repository.setStatus(listOf(b, a, b), ItemStatus.CANCELLED) })
        assertEquals(0, write { repository.setStatus(emptyList(), ItemStatus.CANCELLED) })
        assertEquals(0, write { repository.setStatus(listOf(stays + 1000), ItemStatus.CANCELLED) })

        assertEquals(
            mapOf(a to ItemStatus.CANCELLED, b to ItemStatus.CANCELLED, stays to ItemStatus.OPEN),
            write { repository.findByIds(listOf(a, b, stays)) }.associate { it.id to it.itemStatus },
        )
        assertEquals(1, write { repository.setStatus(listOf(a), ItemStatus.OPEN) }, "a revert re-opens the line")
        assertEquals(ItemStatus.OPEN, write { repository.findById(a)!!.itemStatus })
    }

    @Test
    fun `cancelOpen cancels only the named lines that are still OPEN`() {
        val a = line()
        val b = line()
        val alreadyCancelled = line()
        val stays = line()
        write { repository.setStatus(listOf(alreadyCancelled), ItemStatus.CANCELLED) }

        assertEquals(2, write { repository.cancelOpen(listOf(b, a, alreadyCancelled, b)) }, "a line no longer OPEN is not counted")
        assertEquals(0, write { repository.cancelOpen(emptyList()) })
        assertEquals(0, write { repository.cancelOpen(listOf(a)) }, "a second cancel of the same line changes nothing")

        assertEquals(
            mapOf(a to ItemStatus.CANCELLED, b to ItemStatus.CANCELLED, alreadyCancelled to ItemStatus.CANCELLED, stays to ItemStatus.OPEN),
            write { repository.findByIds(listOf(a, b, alreadyCancelled, stays)) }.associate { it.id to it.itemStatus },
        )
    }

    @Test
    fun `moveOrdersToSession moves only the named orders`() {
        val (moved, stays) =
            write { EcrTestSeeds.order(engine.driver, session, employee) to EcrTestSeeds.order(engine.driver, session, employee) }

        assertEquals(1, write { repository.moveOrdersToSession(listOf(moved, moved), otherSession) })
        assertEquals(0, write { repository.moveOrdersToSession(emptyList(), otherSession) })

        assertEquals(
            mapOf(moved to otherSession, stays to session),
            write { listOf(moved, stays).associateWith { orderSessionOf(it) } },
        )
    }

    private fun orderSessionOf(orderId: Long): Long =
        engine.driver
            .executeQuery(
                null,
                "SELECT table_session_id FROM t_order WHERE id = ?",
                { cursor -> QueryResult.Value(if (cursor.next().value) cursor.getLong(0) else null) },
                1,
            ) { bindLong(0, orderId) }
            .value!!

    @Test
    fun `findByIds reads past 500 ids in chunks, by id`() {
        val lines = write { (1..1_001).map { EcrTestSeeds.orderItem(engine.driver, session, product, vat) } }
        val queries = AtomicInteger()
        val counting = OrderItemRepositoryImpl(countingQueries(queries))

        assertEquals(lines, write { counting.findByIds(lines.reversed() + lines.take(3)) }.map { it.id })
        assertEquals(3, queries.get(), "1001 distinct ids in chunks of 500")
    }

    @Test
    fun `byOrders chunks past 500 order ids and keeps id order across chunks`() {
        // Order i holds line n-i, so the line order runs against the order-id order of the chunks.
        val orders = write { (1..1_001).map { EcrTestSeeds.order(engine.driver, session, employee) } }
        val lines = write { orders.reversed().map { EcrTestSeeds.orderItem(engine.driver, session, product, vat, ordersId = it) } }
        touch(lines.min())
        val queries = AtomicInteger()
        val counting = OrderItemRepositoryImpl(countingQueries(queries))

        val read = write { counting.byOrders(orders + orders.take(3)) }

        assertEquals(lines.sorted(), read.map { it.id })
        assertEquals(orders.reversed(), read.map { it.orderId })
        assertEquals(3, queries.get(), "1001 distinct ids in chunks of 500")
    }

    @Test
    fun `findByIds of an empty set runs no query`() {
        val queries = AtomicInteger()
        val counting = OrderItemRepositoryImpl(countingQueries(queries))

        assertEquals(emptyList(), write { counting.findByIds(emptyList()) })
        assertEquals(emptyList(), write { counting.byOrders(emptyList()) })
        assertEquals(emptyMap(), write { counting.extrasOf(emptySet()) })
        assertEquals(0, queries.get())

        write { counting.findByIds(listOf(1L)) }
        assertEquals(1, queries.get(), "the counter sees a query that runs")
    }

    @Test
    fun `extrasOf groups by item, ordered by id`() {
        val a = line()
        val b = line()
        val plain = line()
        val (cheese, bacon, sauce) =
            write {
                val driver = engine.driver
                val bacon = EcrTestSeeds.itemExtra(driver, a, "Bacon", priceDelta = "1.5000", groupName = "Toppings", quantity = 2)
                val sauce = EcrTestSeeds.itemExtra(driver, b, "Sauce")
                val cheese = EcrTestSeeds.itemExtra(driver, a, "Cheese", priceDelta = "0.5000")
                driver.execute(null, "UPDATE item_extras SET quantity = 2 WHERE id = ?", 1) { bindLong(0, bacon) }
                Triple(cheese, bacon, sauce)
            }

        val extras = write { repository.extrasOf(listOf(a, b, plain)) }

        assertEquals(setOf(a, b), extras.keys)
        assertEquals(
            listOf(
                ItemExtraRecord(bacon, a, null, "Bacon", Decimal.parse("1.5000"), "Toppings", null, 2),
                ItemExtraRecord(cheese, a, null, "Cheese", Decimal.parse("0.5000"), null, null, 1),
            ),
            extras[a],
        )
        assertEquals(listOf(sauce), extras[b]!!.map { it.id })
        assertEquals("1.5000", extras[a]!!.first().priceDelta.toPlainString())
    }

    @Test
    fun `insert writes OPEN, scale 4 money, discount at scale 2`() {
        val order = write { EcrTestSeeds.order(engine.driver, session, employee) }

        val (id, counter) =
            write {
                val id =
                    repository.insert(
                        NewOrderItem(
                            orderId = order,
                            sessionId = session,
                            productId = product,
                            unitPrice = Decimal.parse("16.9"),
                            finalPrice = Decimal.parse("14.37"),
                            vatId = vat,
                            discount = Decimal.parse("0.85"),
                            customPrice = true,
                            takeAway = true,
                            sideNotes = "no onions",
                        ),
                    )
                val counter =
                    repository.insert(
                        NewOrderItem(
                            orderId = null,
                            sessionId = session,
                            productId = product,
                            unitPrice = Decimal.parse("30"),
                            finalPrice = Decimal.parse("30.00"),
                            vatId = vat,
                            discount = Decimal.parse("1"),
                            customPrice = false,
                            takeAway = false,
                            sideNotes = null,
                        ),
                    )
                repository.insertExtras(
                    listOf(
                        NewItemExtra(id, null, "Bacon", Decimal.parse("1.5"), "Toppings", null, 3),
                        NewItemExtra(id, null, "Sauce", Decimal.parse("0"), null, null, 1),
                    ),
                )
                repository.insertExtras(emptyList())
                id to counter
            }

        val lines = write { repository.findByIds(listOf(counter, id)) }
        assertEquals(listOf(id, counter), lines.map { it.id })
        val line = lines.first()
        assertEquals(ItemStatus.OPEN, line.itemStatus)
        assertEquals(false, line.transferred)
        assertEquals(order, line.orderId)
        assertEquals(listOf(true, true, "no onions"), listOf(line.customPrice, line.takeAway, line.sideNotes))
        assertEquals(
            listOf("16.9000", "14.3700", "0.85"),
            listOf(line.unitPrice, line.finalPrice, line.discount).map { it.toPlainString() },
            "the money at scale 4, the discount at scale 2",
        )
        val unordered = lines.last()
        assertNull(unordered.orderId, "a counter line has no order")
        assertEquals(listOf("30.0000", "30.0000", "1.00"), listOf(unordered.unitPrice, unordered.finalPrice, unordered.discount).map { it.toPlainString() })

        val extras = write { repository.extrasOf(listOf(id)) }.getValue(id)
        assertEquals(listOf("Bacon" to 3, "Sauce" to 1), extras.map { it.optionName to it.quantity })
        assertEquals(listOf("1.5000", "0.0000"), extras.map { it.priceDelta.toPlainString() })
        assertEquals(listOf("Toppings", null), extras.map { it.groupName })
    }

    private fun productNumber(): String =
        engine.driver
            .executeQuery(null, "SELECT product_number FROM product WHERE id = ?", { cursor ->
                cursor.next()
                QueryResult.Value(cursor.getString(0)!!)
            }, 1) { bindLong(0, product) }
            .value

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
    fun `byBills and billSources match the bill_id and duplicated_from_bill_id keys`() {
        val (sale, rebill, untouched) =
            write {
                val driver = engine.driver
                Triple(
                    EcrTestSeeds.bill(driver, session, employee),
                    EcrTestSeeds.bill(driver, session, employee),
                    EcrTestSeeds.bill(driver, session, employee),
                )
            }
        val (saleFirst, saleSecond, copy, fresh) =
            write {
                val driver = engine.driver
                listOf(
                    EcrTestSeeds.orderItem(driver, session, product, vat, billId = sale, itemStatus = "PAID"),
                    EcrTestSeeds.orderItem(driver, session, product, vat, billId = sale, itemStatus = "PAID"),
                    EcrTestSeeds.orderItem(driver, session, product, vat, billId = rebill, duplicatedFromBillId = sale, itemStatus = "PAID"),
                    EcrTestSeeds.orderItem(driver, session, product, vat, billId = rebill, itemStatus = "PAID"),
                )
            }
        line()
        touch(saleFirst)

        assertEquals(listOf(saleFirst, saleSecond, copy, fresh), write { repository.byBills(listOf(rebill, sale, untouched)).map { it.id } })
        assertEquals(listOf(sale, sale), write { repository.byBills(listOf(sale)).map { it.billId } })
        assertEquals(emptyList(), write { repository.byBills(emptyList()) })

        val sources = write { repository.billSources(listOf(sale, rebill, untouched)) }
        assertEquals(setOf(sale, rebill), sources.keys, "a bill without lines has no entry")
        assertEquals(listOf<Long?>(null), sources.getValue(sale), "distinct per bill")
        assertEquals(setOf(sale, null), sources.getValue(rebill).toSet())
        assertEquals(emptyMap(), write { repository.billSources(emptyList()) })
    }

    @Test
    fun `lockForBill counts only lines of the session`() {
        val mine = line()
        val paid = line(status = "PAID")
        val foreign = line(sessionId = otherSession)

        val counted = write { repository.lockForBill(listOf(mine, paid, foreign, mine), session) }

        assertEquals(2, counted, "the session's two lines, the foreign one neither locked nor counted, the repeat once")
        assertEquals(
            listOf(ItemStatus.OPEN, ItemStatus.PAID, ItemStatus.OPEN),
            write { repository.findByIds(listOf(mine, paid, foreign)) }.map { it.itemStatus },
            "the lock writes no value",
        )
        assertEquals(0, write { repository.lockForBill(emptyList(), session) })
    }

    @Test
    fun `markPaid sets status and bill`() {
        val bill = write { EcrTestSeeds.bill(engine.driver, session, employee) }
        val first = line()
        val second = line()
        val left = line()

        val changed = write { repository.markPaid(listOf(first, second), bill) }

        assertEquals(2, changed)
        val rows = write { repository.findByIds(listOf(first, second, left)) }.associateBy { it.id }
        assertEquals(ItemStatus.PAID to bill, rows.getValue(first).let { it.itemStatus to it.billId })
        assertEquals(ItemStatus.PAID to bill, rows.getValue(second).let { it.itemStatus to it.billId })
        assertEquals(ItemStatus.OPEN to null, rows.getValue(left).let { it.itemStatus to it.billId })
        assertEquals(0, write { repository.markPaid(emptyList(), bill) })
    }

    @Test
    fun `insert writes a Storno copy's source bill and transferred flag`() {
        val bill = write { EcrTestSeeds.bill(engine.driver, session, employee) }

        val id =
            write {
                repository.insert(
                    NewOrderItem(
                        orderId = null,
                        sessionId = session,
                        productId = product,
                        unitPrice = Decimal.parse("5"),
                        finalPrice = Decimal.parse("5"),
                        vatId = vat,
                        discount = Decimal.parse("1"),
                        customPrice = false,
                        takeAway = false,
                        sideNotes = null,
                        duplicatedFromBillId = bill,
                        transferred = true,
                    ),
                )
            }

        val record = write { repository.findById(id) }!!
        assertEquals(bill to true, record.duplicatedFromBillId to record.transferred)
        assertEquals(ItemStatus.OPEN, record.itemStatus)
    }
}
