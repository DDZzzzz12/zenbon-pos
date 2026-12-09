package org.example.project.features.table

import kotlinx.coroutines.runBlocking
import kotlinx.datetime.LocalDateTime
import org.example.project.db.DatabaseEngine
import org.example.project.db.DbErrorKind
import org.example.project.db.EcrTestRows
import org.example.project.db.EcrTestSeeds
import org.example.project.db.adapters.LocalDateTimeTextAdapter
import org.example.project.features.customer.data.repository.CustomerAddressRepositoryImpl
import org.example.project.features.customer.domain.models.NewCustomerAddress
import org.example.project.features.table.data.repository.TableSessionRepositoryImpl
import org.example.project.features.table.domain.models.TableSessionFilter
import org.example.project.features.table.domain.models.TableSessionRecord
import org.example.project.features.table.domain.repository.TableSessionRepository
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import java.util.UUID
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Behaviour [TableSessionRepositoryImpl] must show on every engine; each call runs in the engine's write
 * transaction. The order case updates the first session after the others are inserted, so on PostgreSQL its
 * row moves behind them in a heap scan and only the ORDER BY can put the list right.
 */
abstract class TableSessionRepositoryContract {
    abstract fun newEngine(): DatabaseEngine

    /** Cleanup that must run once the engine is closed (deleting a database file). */
    protected open fun afterEngineClosed() = Unit

    protected lateinit var engine: DatabaseEngine
    private lateinit var repository: TableSessionRepositoryImpl

    private val clock = LocalDateTime(2032, 3, 4, 5, 6, 7, 0)
    private var locationType = 0L
    private lateinit var employee: UUID

    @BeforeEach
    fun setUpContract() {
        engine = newEngine()
        repository = TableSessionRepositoryImpl(engine) { clock }
        write {
            locationType = EcrTestSeeds.locationType(engine.driver)
            employee = EcrTestSeeds.employee(engine.driver, UUID.randomUUID())
        }
    }

    @AfterEach
    fun closeEngine() {
        engine.close()
        afterEngineClosed()
    }

    private fun <T> write(block: () -> T): T = runBlocking { engine.transactor.run(write = true, block = block) }

    private fun table(number: String = "S${UUID.randomUUID().toString().take(6)}"): Long = write { EcrTestSeeds.rTable(engine.driver, locationType, number) }

    /** A session on [tableId] owned by [owner], started at [start]; [completed] sets the flag. */
    private fun session(
        tableId: Long,
        start: LocalDateTime = at(10),
        owner: UUID = employee,
        completed: Boolean = false,
    ): Long =
        write {
            val id = EcrTestSeeds.tableSession(engine.driver, tableId, owner)
            engine.driver.execute(null, "UPDATE table_session SET start_time = ?, completed = ? WHERE table_session_id = ?", 3) {
                bindString(0, LocalDateTimeTextAdapter.encode(start))
                bindBoolean(1, completed)
                bindLong(2, id)
            }
            id
        }

    private fun at(hour: Int) = LocalDateTime(2030, 1, 1, hour, 0, 0, 0)

    private fun customer(): UUID = write { EcrTestSeeds.customer(engine.driver) }

    private fun address(customerId: UUID): UUID =
        write {
            CustomerAddressRepositoryImpl(engine) { at(9) }
                .create(
                    NewCustomerAddress(
                        customerId = customerId,
                        addressType = "delivery",
                        isDefault = false,
                        street = "Hauptstr.",
                        houseNumber = "1",
                        apartment = null,
                        postalCode = "10115",
                        city = "Berlin",
                        state = null,
                        country = "Germany",
                        additionalInfo = null,
                        latitude = null,
                        longitude = null,
                    ),
                ).id
        }

    private fun list(
        filter: TableSessionFilter = TableSessionFilter(),
        limit: Int = 50,
        offset: Int = 0,
    ): List<Long> = write { repository.list(filter, limit, offset) }.map { it.id }

    private fun find(id: Long): TableSessionRecord = assertNotNull(write { repository.findById(id) })

    @Test
    fun `countOpen counts every session not completed, training ones and ended ones included`() {
        assertEquals(0L, write { repository.countOpen() })
        session(table())
        session(table(), completed = true)
        val ended = session(table())
        write {
            engine.driver.execute(null, "UPDATE table_session SET end_time = ? WHERE table_session_id = ?", 2) {
                bindString(0, LocalDateTimeTextAdapter.encode(at(11)))
                bindLong(1, ended)
            }
        }
        val trainingTable = table()
        write { repository.open(trainingTable, employee, isTraining = true) }

        assertEquals(3L, write { repository.countOpen() })
    }

    @Test
    fun `findById returns every field`() {
        val tableId = table("TS1")
        val id = session(tableId)
        val customerId = customer()
        val addressId = address(customerId)
        val zbon = write { EcrTestSeeds.zbon(engine.driver) }
        val start = LocalDateTime(2031, 2, 3, 4, 5, 6, 789_012_000)
        val end = LocalDateTime(2031, 2, 3, 5, 6, 7, 123_456_000)
        write {
            engine.driver.execute(
                null,
                "UPDATE table_session SET start_time = ?, end_time = ?, completed = ?, zbon_id = ?, note = ?, session_type = ?, " +
                    "is_training = ?, delivery = ?, customer_id = ?, delivery_address_id = ?, delivery_phone_number = ? " +
                    "WHERE table_session_id = ?",
                12,
            ) {
                bindString(0, LocalDateTimeTextAdapter.encode(start))
                bindString(1, LocalDateTimeTextAdapter.encode(end))
                bindBoolean(2, true)
                bindLong(3, zbon)
                bindString(4, "window seat")
                bindString(5, "DELIVERY")
                bindBoolean(6, true)
                bindBoolean(7, true)
                bindString(8, customerId.toString())
                bindString(9, addressId.toString())
                bindString(10, "+49 30 1234")
                bindLong(11, id)
            }
        }

        assertEquals(
            TableSessionRecord(
                id = id,
                tableId = tableId,
                tableNumber = "TS1",
                employeeId = employee,
                startTime = start,
                endTime = end,
                completed = true,
                zBonId = zbon,
                note = "window seat",
                sessionType = "DELIVERY",
                isTraining = true,
                delivery = true,
                customerId = customerId,
                deliveryAddressId = addressId,
                deliveryPhoneNumber = "+49 30 1234",
            ),
            find(id),
        )
    }

    @Test
    fun `findById of a fresh session has the defaults and null for an unknown id`() {
        val tableId = table("TS2")
        val id = session(tableId, start = at(8))

        assertEquals(
            TableSessionRecord(
                id = id,
                tableId = tableId,
                tableNumber = "TS2",
                employeeId = employee,
                startTime = at(8),
                endTime = null,
                completed = false,
                zBonId = null,
                note = null,
                sessionType = "DINING",
                isTraining = false,
                delivery = false,
                customerId = null,
                deliveryAddressId = null,
                deliveryPhoneNumber = null,
            ),
            find(id),
        )
        assertNull(write { repository.findById(999_999) })
    }

    @Test
    fun `list filters table, employee, completed and the date window`() {
        val tableA = table()
        val tableB = table()
        val other = write { EcrTestSeeds.employee(engine.driver, UUID.randomUUID()) }
        val early = session(tableA, start = at(8), completed = true)
        val onStart = session(tableA, start = at(10))
        val onEnd = session(tableB, start = at(12), owner = other, completed = true)
        val late = session(tableB, start = at(14))

        assertEquals(listOf(onStart, early), list(TableSessionFilter(tableId = tableA)))
        assertEquals(listOf(onEnd), list(TableSessionFilter(employeeId = other)))
        assertEquals(listOf(late, onStart), list(TableSessionFilter(completed = false)))
        assertEquals(listOf(onEnd, early), list(TableSessionFilter(completed = true)))
        // Both bounds inclusive.
        assertEquals(listOf(onEnd, onStart), list(TableSessionFilter(startDate = at(10), endDate = at(12))))
        assertEquals(listOf(late, onEnd, onStart), list(TableSessionFilter(startDate = at(10))))
        assertEquals(
            listOf(onEnd),
            list(TableSessionFilter(tableId = tableB, employeeId = other, completed = true, startDate = at(10), endDate = at(12))),
        )
        assertTrue(list(TableSessionFilter(tableId = tableB, completed = true, employeeId = employee)).isEmpty())
    }

    @Test
    fun `endDate alone is ignored`() {
        val tableId = table()
        val early = session(tableId, start = at(8))
        val late = session(tableId, start = at(14))

        assertEquals(listOf(late, early), list(TableSessionFilter(endDate = at(9))))
    }

    @Test
    fun `ordered by id descending, paged`() {
        val tableId = table()
        val first = session(tableId)
        val second = session(tableId)
        val third = session(tableId)
        val fourth = session(tableId)
        write {
            engine.driver.execute(null, "UPDATE table_session SET note = 'moved' WHERE table_session_id = ?", 1) { bindLong(0, first) }
        }

        assertEquals(listOf(fourth, third, second, first), list())
        assertEquals(listOf(third, second), list(limit = 2, offset = 1))
        assertTrue(list(limit = 2, offset = 4).isEmpty())
    }

    @Test
    fun `openItemIds returns only OPEN lines of that session, ascending`() {
        val tableId = table()
        val id = session(tableId)
        val other = session(tableId)
        val (openA, openB) =
            write {
                val vat = EcrTestSeeds.vat(engine.driver, "V1")
                val product = EcrTestSeeds.product(engine.driver, EcrTestSeeds.productCategory(engine.driver))
                val a = EcrTestSeeds.orderItem(engine.driver, id, product, vat)
                EcrTestSeeds.orderItem(engine.driver, id, product, vat, itemStatus = "PAID")
                EcrTestSeeds.orderItem(engine.driver, other, product, vat)
                EcrTestSeeds.orderItem(engine.driver, id, product, vat, itemStatus = "CANCELLED")
                val b = EcrTestSeeds.orderItem(engine.driver, id, product, vat)
                engine.driver.execute(null, "UPDATE t_order_item SET final_price = '1.0000' WHERE id = ?", 1) { bindLong(0, a) }
                a to b
            }

        assertEquals(listOf(openA, openB), write { repository.openItemIds(id) })
        assertTrue(write { repository.openItemIds(999_999) }.isEmpty())
    }

    @Test
    fun `assignCustomer without delivery leaves the delivery address as it was`() {
        val id = session(table())
        val first = customer()
        val address = address(first)
        assertTrue(write { repository.setDeliveryAddress(id, address) })
        val second = customer()

        assertTrue(write { repository.assignCustomer(id, second, delivery = false, deliveryPhoneNumber = "0301") })

        val read = find(id)
        assertEquals(second, read.customerId)
        assertFalse(read.delivery)
        assertEquals("0301", read.deliveryPhoneNumber)
        assertEquals(address, read.deliveryAddressId)
        assertFalse(write { repository.assignCustomer(999_999, second, delivery = true, deliveryPhoneNumber = null) })
    }

    @Test
    fun `assignCustomer with delivery sets the flag and clears the phone number when none is given`() {
        val id = session(table())
        val customerId = customer()
        write { repository.assignCustomer(id, customerId, delivery = false, deliveryPhoneNumber = "0301") }

        write { repository.assignCustomer(id, customerId, delivery = true, deliveryPhoneNumber = null) }

        val read = find(id)
        assertTrue(read.delivery)
        assertNull(read.deliveryPhoneNumber)
    }

    @Test
    fun `setDeliveryAddress writes the address and nothing else`() {
        val id = session(table())
        val customerId = customer()
        val address = address(customerId)
        val before = find(id)

        assertTrue(write { repository.setDeliveryAddress(id, address) })

        assertEquals(before.copy(deliveryAddressId = address), find(id))
        assertFalse(write { repository.setDeliveryAddress(999_999, address) })
    }

    @Test
    fun `clearCustomer resets all four columns`() {
        val id = session(table())
        val customerId = customer()
        val address = address(customerId)
        write {
            repository.setDeliveryAddress(id, address)
            repository.assignCustomer(id, customerId, delivery = true, deliveryPhoneNumber = "0301")
        }
        val before = find(id)

        assertTrue(write { repository.clearCustomer(id) })

        assertEquals(before.copy(customerId = null, deliveryAddressId = null, delivery = false, deliveryPhoneNumber = null), find(id))
        assertFalse(write { repository.clearCustomer(999_999) })
    }

    @Test
    fun `an unknown customer is a foreign key violation`() {
        val id = session(table())

        val failure = assertFailsWith<Throwable> { write { repository.assignCustomer(id, UUID.randomUUID(), delivery = false, deliveryPhoneNumber = null) } }

        assertEquals(DbErrorKind.FOREIGN_KEY_VIOLATION, engine.errors.kindOf(failure), "got $failure")
    }

    @Test
    fun `activeByTable returns the lowest open id, skipping completed sessions and other tables`() {
        val tableId = table()
        val done = session(tableId, completed = true)
        val first = session(tableId)
        val second = session(tableId)
        session(table())
        // On PostgreSQL the updated row moves behind the others in a heap scan; only the ORDER BY keeps it first.
        write { repository.setNote(first, "moved") }

        assertEquals(first, write { repository.activeByTable(tableId) }?.id)
        assertTrue(done < first && first < second)
        val empty = table()
        assertNull(write { repository.activeByTable(empty) })
    }

    @Test
    fun `open inserts a dining session started now and writes no table row`() {
        val tableId = table("TS_OPEN")

        val id = write { repository.open(tableId, employee, isTraining = true) }

        assertEquals(
            TableSessionRecord(
                id = id,
                tableId = tableId,
                tableNumber = "TS_OPEN",
                employeeId = employee,
                startTime = clock,
                endTime = null,
                completed = false,
                zBonId = null,
                note = null,
                sessionType = "DINING",
                isTraining = true,
                delivery = false,
                customerId = null,
                deliveryAddressId = null,
                deliveryPhoneNumber = null,
            ),
            find(id),
        )
    }

    @Test
    fun `complete ends the session now and replaces the note only when one is given`() {
        val keep = session(table())
        val replace = session(table())
        write {
            repository.setNote(keep, "old")
            repository.setNote(replace, "old")
        }
        val before = find(keep)

        assertTrue(write { repository.complete(keep, note = null) })
        assertTrue(write { repository.complete(replace, note = "new") })

        assertEquals(before.copy(completed = true, endTime = clock), find(keep))
        assertEquals("new", find(replace).note)
        assertFalse(write { repository.complete(999_999, note = null) })
    }

    @Test
    fun `reopen clears completion and end time`() {
        val id = session(table())
        write {
            repository.setNote(id, "kept")
            repository.complete(id, note = null)
        }
        val completed = find(id)
        assertTrue(completed.completed)

        assertTrue(write { repository.reopen(id) })

        assertEquals(completed.copy(completed = false, endTime = null), find(id))
        assertFalse(write { repository.reopen(999_999) })
    }

    @Test
    fun `setNote and moveToTable write only their columns`() {
        val id = session(table())
        val target = table("TS_MOVE")
        val other = write { EcrTestSeeds.employee(engine.driver, UUID.randomUUID()) }
        val before = find(id)

        assertTrue(write { repository.setNote(id, "window") })
        assertTrue(write { repository.moveToTable(id, target, other) })

        assertEquals(before.copy(note = "window", tableId = target, tableNumber = "TS_MOVE", employeeId = other), find(id))
        assertFalse(write { repository.setNote(999_999, "x") })
        assertFalse(write { repository.moveToTable(999_999, target, other) })
    }

    @Test
    fun `setSessionType writes only the session type`() {
        val id = session(table())
        val before = find(id)

        assertTrue(write { repository.setSessionType(id, "VOUCHER") })

        assertEquals(before.copy(sessionType = "VOUCHER"), find(id))
        assertFalse(write { repository.setSessionType(999_999, "VOUCHER") })
    }

    @Test
    fun `lockRow returns whether the session exists and changes no column`() {
        val id = session(table())
        write { repository.setNote(id, "n") }
        val before = find(id)

        assertTrue(write { repository.lockRow(id) })
        assertFalse(write { repository.lockRow(999_999) })

        assertEquals(before, find(id))
    }

    @Test
    fun `byIds returns the existing sessions by id`() {
        val second = session(table())
        val first = session(table())
        val third = session(table())

        assertEquals(listOf(second, first, third).sorted(), write { repository.byIds(listOf(third, first + 1000, second, first, third)) }.map { it.id })
        assertEquals(find(first), write { repository.byIds(listOf(first)) }.single())
        assertEquals(emptyList(), write { repository.byIds(emptyList()) })
    }

    /** The repository the Z-Bon closing cases run against: the record implementation, unless a leg swaps in another. */
    protected open fun closingRepository(engine: DatabaseEngine): TableSessionRepository = TableSessionRepositoryImpl(engine) { clock }

    /** Sets session [id]'s completion, end time, training flag and Z-Bon. */
    private fun state(
        id: Long,
        completed: Boolean,
        endTime: LocalDateTime?,
        training: Boolean = false,
        zBon: Long? = null,
    ) = write {
        engine.driver.execute(null, "UPDATE table_session SET completed = ?, end_time = ?, is_training = ?, zbon_id = ? WHERE table_session_id = ?", 5) {
            bindBoolean(0, completed)
            bindString(1, endTime?.let(LocalDateTimeTextAdapter::encode))
            bindBoolean(2, training)
            bindLong(3, zBon)
            bindLong(4, id)
        }
    }

    /** Every column of session [id] but `zbon_id`, as text. */
    private fun sessionRow(id: Long) = EcrTestRows.columns(engine.driver, "table_session", "table_session_id", id, SESSION_COLUMNS_BUT_ZBON)

    @Test
    fun `closing openNonTraining is not completed or without an end time, training left out, by id`() {
        val zBon = write { EcrTestSeeds.zbon(engine.driver) }
        val endedOpen = session(table())
        val open = session(table())
        val completedNoEnd = session(table())
        val done = session(table())
        val training = session(table())
        val doneClosed = session(table())
        state(endedOpen, completed = false, endTime = at(12))
        state(open, completed = false, endTime = null)
        state(completedNoEnd, completed = true, endTime = null)
        state(done, completed = true, endTime = at(12))
        state(training, completed = false, endTime = null, training = true)
        state(doneClosed, completed = true, endTime = at(12), zBon = zBon)
        // Rewrites the first session last, so on PostgreSQL its row moves behind the others in a heap scan.
        write {
            engine.driver.execute(null, "UPDATE table_session SET note = ? WHERE table_session_id = ?", 2) {
                bindString(0, "moved")
                bindLong(1, endedOpen)
            }
        }

        val read = write { closingRepository(engine).openNonTraining() }

        assertEquals(listOf(endedOpen, open, completedNoEnd), read.map { it.id })
        assertEquals(listOf(endedOpen, open, completedNoEnd).map(::find), read, "whole records")
    }

    @Test
    fun `closing completedUnclosedIds keeps training, skips open and closed sessions, by id`() {
        val zBon = write { EcrTestSeeds.zbon(engine.driver) }
        val done = session(table())
        val open = session(table())
        val training = session(table())
        val closed = session(table())
        val completedNoEnd = session(table())
        state(done, completed = true, endTime = at(12))
        state(open, completed = false, endTime = at(12))
        state(training, completed = true, endTime = at(12), training = true)
        state(closed, completed = true, endTime = at(12), zBon = zBon)
        state(completedNoEnd, completed = true, endTime = null)
        write {
            engine.driver.execute(null, "UPDATE table_session SET note = ? WHERE table_session_id = ?", 2) {
                bindString(0, "moved")
                bindLong(1, done)
            }
        }

        assertEquals(listOf(done, training, completedNoEnd), write { closingRepository(engine).completedUnclosedIds() })
    }

    @Test
    fun `closing first is the lowest id, training or not, and null without a session`() {
        assertNull(write { closingRepository(engine).first() })
        val lowest = session(table(), start = at(15))
        session(table(), start = at(8))
        state(lowest, completed = true, endTime = at(16), training = true)

        assertEquals(find(lowest), write { closingRepository(engine).first() })
    }

    @Test
    fun `closing stampZBon writes only zbon_id and only the given ids`() {
        val sessions = listOf(session(table()), session(table()), session(table()))
        val zBon = write { EcrTestSeeds.zbon(engine.driver) }
        val before = write { sessions.associateWith(::sessionRow) }
        val closing = closingRepository(engine)

        assertEquals(2, write { closing.stampZBon(listOf(sessions[2], sessions[0], sessions[2], sessions[2] + 1000), zBon) })

        write {
            assertEquals(listOf(zBon, null, zBon), sessions.map { EcrTestRows.zBonId(engine.driver, "table_session", "table_session_id", it) })
            sessions.forEach { assertEquals(before[it], sessionRow(it), "session $it: no other column changed") }
        }
        assertEquals(0, write { closing.stampZBon(emptyList(), zBon) })
    }

    @Test
    fun `closing stampZBon chunks past 500 ids`() {
        val tableId = table()
        val (sessions, zBon) = write { (1..1_001).map { EcrTestSeeds.tableSession(engine.driver, tableId, employee) } to EcrTestSeeds.zbon(engine.driver) }
        val other = session(tableId)

        assertEquals(1_001, write { closingRepository(engine).stampZBon(sessions.reversed() + sessions.take(3), zBon) })

        assertEquals(1_001L, write { EcrTestRows.countInZBon(engine.driver, "table_session", zBon) })
        assertNull(write { EcrTestRows.zBonId(engine.driver, "table_session", "table_session_id", other) })
    }

    private companion object {
        val SESSION_COLUMNS_BUT_ZBON =
            listOf(
                "table_id",
                "employee_id",
                "start_time",
                "end_time",
                "completed",
                "note",
                "session_type",
                "tse_transaction_id",
                "is_training",
                "delivery",
                "customer_id",
                "delivery_address_id",
                "delivery_phone_number",
            )
    }
}
