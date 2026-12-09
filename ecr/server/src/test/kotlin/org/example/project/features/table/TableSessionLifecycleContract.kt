package org.example.project.features.table

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.datetime.LocalDateTime
import org.example.project.core.domain.enums.employee.EmployeeRole
import org.example.project.core.domain.enums.employee.EmploymentStatus
import org.example.project.core.domain.enums.rTable.TableStatus
import org.example.project.db.DatabaseEngine
import org.example.project.db.EcrTestSeeds
import org.example.project.features.employee.domain.models.EmployeeRecord
import org.example.project.features.order.data.repository.OrderItemRepositoryImpl
import org.example.project.features.table.data.repository.RTableRepositoryImpl
import org.example.project.features.table.data.repository.TableSessionRepositoryImpl
import org.example.project.features.table.data.service.TableSessionLifecycle
import org.example.project.features.table.domain.models.RTableRecord
import org.example.project.features.table.domain.models.RTableSessionRef
import org.example.project.features.table.domain.models.TableSessionRecord
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Behaviour [TableSessionLifecycle] must show on every engine, each call in the engine's write transaction.
 *
 * The lock case runs two threads, each in its own write transaction: A locks a session and holds its transaction
 * open for 300 ms; B starts once A holds the lock. On SQLite B's `BEGIN IMMEDIATE` already waits behind A, so only
 * the PostgreSQL leg exercises the row lock itself: a lock that took no row lock lets B through at once and fails
 * the ordering assertion.
 */
abstract class TableSessionLifecycleContract {
    abstract fun newEngine(): DatabaseEngine

    /** Cleanup that must run once the engine is closed (deleting a database file). */
    protected open fun afterEngineClosed() = Unit

    protected lateinit var engine: DatabaseEngine
    private lateinit var sessions: TableSessionRepositoryImpl
    private lateinit var tables: RTableRepositoryImpl
    private lateinit var lifecycle: TableSessionLifecycle

    private val clock = LocalDateTime(2031, 5, 6, 7, 8, 9, 0)
    private var locationType = 0L
    private lateinit var waiter: UUID

    @BeforeEach
    fun setUpContract() {
        engine = newEngine()
        sessions = TableSessionRepositoryImpl(engine) { clock }
        tables = RTableRepositoryImpl(engine) { clock }
        lifecycle = TableSessionLifecycle(sessions, tables, OrderItemRepositoryImpl(engine) { clock })
        write {
            locationType = EcrTestSeeds.locationType(engine.driver)
            waiter = EcrTestSeeds.employee(engine.driver, UUID.randomUUID())
        }
    }

    @AfterEach
    fun closeEngine() {
        engine.close()
        afterEngineClosed()
    }

    private fun <T> write(block: () -> T): T = runBlocking { engine.transactor.run(write = true, block = block) }

    private fun table(status: String = "FREE"): RTableRecord = write { tables.findById(EcrTestSeeds.rTable(engine.driver, locationType, status = status))!! }

    private fun tableRecord(id: Long): RTableRecord = assertNotNull(write { tables.findById(id) })

    private fun sessionRecord(id: Long): TableSessionRecord = assertNotNull(write { sessions.findById(id) })

    /** A session on [tableId] the table points at (OCCUPIED), seeded raw. */
    private fun seatedSession(tableId: Long): Long =
        write {
            EcrTestSeeds.tableSession(engine.driver, tableId, waiter).also { id ->
                EcrTestSeeds.setCurrentSession(engine.driver, tableId, id)
                engine.driver.execute(null, "UPDATE r_table SET table_status = 'OCCUPIED' WHERE table_id = ?", 1) { bindLong(0, tableId) }
            }
        }

    private fun line(
        sessionId: Long,
        status: String,
    ) = write {
        val vat = EcrTestSeeds.vat(engine.driver, "V${UUID.randomUUID().toString().take(8)}")
        val product = EcrTestSeeds.product(engine.driver, EcrTestSeeds.productCategory(engine.driver))
        EcrTestSeeds.orderItem(engine.driver, sessionId, product, vat, itemStatus = status)
    }

    private fun owner(
        id: UUID = waiter,
        role: EmployeeRole = EmployeeRole.CASHIER,
        training: Boolean = false,
    ) = EmployeeRecord(
        id = id,
        username = "u-$id",
        passwordHash = "x",
        employeeNumber = "E1",
        employmentStatus = EmploymentStatus.ACTIVE,
        infoId = null,
        role = role,
        pin = null,
        createdAt = clock,
        updatedAt = clock,
        lastLogin = null,
        notes = null,
        languagePreference = "de",
        trainingMode = training,
        defaultCostCenterId = null,
        personnelNumber = null,
        inRotationPool = true,
        infoFirstName = null,
        infoLastName = null,
    )

    @Test
    fun `getOrCreate opens one session and occupies the table`() {
        val table = table()

        val (created, session) = write { lifecycle.getOrCreate(table, owner(training = true)) }

        assertTrue(created)
        assertEquals(
            TableSessionRecord(
                id = session.id,
                tableId = table.id,
                tableNumber = table.tableNumber,
                employeeId = waiter,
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
            sessionRecord(session.id),
        )
        // OCCUPIED by the new session; the sync stamp stays (the entity's startSession did not bump it).
        assertEquals(
            table.copy(
                tableStatus = TableStatus.OCCUPIED,
                currentSession = RTableSessionRef(session.id, waiter, completed = false, isTraining = true),
            ),
            tableRecord(table.id),
        )
    }

    @Test
    fun `getOrCreate reuses an open session and refuses a training mismatch`() {
        val table = table()
        val first = write { lifecycle.getOrCreate(table, owner()) }.second
        val other = write { EcrTestSeeds.employee(engine.driver, UUID.randomUUID()) }

        val occupied = tableRecord(table.id)
        val (created, again) = write { lifecycle.getOrCreate(occupied, owner(id = other)) }

        assertFalse(created)
        assertEquals(first, again)
        assertFailsWith<IllegalStateException> { write { lifecycle.getOrCreate(occupied, owner(training = true)) } }
        assertEquals(listOf(first.id), write { listOfNotNull(sessions.activeByTable(table.id)?.id) })
    }

    @Test
    fun `a terminal owner is refused`() {
        val table = table()

        assertFailsWith<IllegalStateException> { write { lifecycle.getOrCreate(table, owner(role = EmployeeRole.TERMINAL_DEVICE)) } }

        assertNull(write { sessions.activeByTable(table.id) })
        assertEquals(table, tableRecord(table.id))
    }

    @Test
    fun `completeIfNoOpenItems keeps a session with an OPEN line and closes one with only PAID or CANCELLED lines, freeing the table`() {
        val table = table()
        val session = write { lifecycle.getOrCreate(table, owner()) }.second
        line(session.id, "PAID")
        val open = line(session.id, "OPEN")
        line(session.id, "CANCELLED")

        assertNull(write { lifecycle.completeIfNoOpenItems(session.id) })
        assertFalse(sessionRecord(session.id).completed)

        write { engine.driver.execute(null, "UPDATE t_order_item SET item_status = 'PAID' WHERE id = ?", 1) { bindLong(0, open) } }
        val closed = assertNotNull(write { lifecycle.completeIfNoOpenItems(session.id) })

        assertEquals(session.copy(completed = true, endTime = clock), closed)
        assertEquals(table, tableRecord(table.id))
        assertNull(write { lifecycle.completeIfNoOpenItems(session.id) }, "an already completed session")
        assertNull(write { lifecycle.completeIfNoOpenItems(999_999) })
    }

    @Test
    fun `complete refuses an unknown, completed or open session`() {
        val table = table()
        val session = write { lifecycle.getOrCreate(table, owner()) }.second
        line(session.id, "OPEN")

        assertFailsWith<NoSuchElementException> { write { lifecycle.complete(999_999) } }
        assertFailsWith<IllegalStateException> { write { lifecycle.complete(session.id) } }
        write { engine.driver.execute(null, "UPDATE t_order_item SET item_status = 'CANCELLED' WHERE table_session_id = ?", 1) { bindLong(0, session.id) } }
        write { lifecycle.complete(session.id) }
        assertFailsWith<IllegalStateException> { write { lifecycle.complete(session.id) } }
    }

    @Test
    fun `end resets an OCCUPIED table that points elsewhere`() {
        val table = table()
        val ended = write { EcrTestSeeds.tableSession(engine.driver, table.id, waiter) }
        val current = seatedSession(table.id)

        write { lifecycle.end(ended, "Counter voucher sale failed") }

        val read = sessionRecord(ended)
        assertTrue(read.completed)
        assertEquals(clock, read.endTime)
        assertEquals("Counter voucher sale failed", read.note)
        assertEquals(TableStatus.FREE, tableRecord(table.id).tableStatus)
        assertNull(tableRecord(table.id).currentSession)
        assertFalse(sessionRecord(current).completed)
    }

    @Test
    fun `end leaves a FREE table that points elsewhere and keeps the note without one`() {
        val table = table()
        val ended = write { EcrTestSeeds.tableSession(engine.driver, table.id, waiter) }
        val other = write { EcrTestSeeds.tableSession(engine.driver, table.id, waiter) }
        write {
            sessions.setNote(ended, "kept")
            EcrTestSeeds.setCurrentSession(engine.driver, table.id, other)
        }
        val before = tableRecord(table.id)

        write { lifecycle.end(ended) }

        assertEquals("kept", sessionRecord(ended).note)
        assertEquals(before, tableRecord(table.id))
    }

    @Test
    fun `completeDetached completes without touching the table and refuses an OPEN line`() {
        val table = table()
        val detached = write { EcrTestSeeds.tableSession(engine.driver, table.id, waiter) }
        val current = seatedSession(table.id)
        val before = tableRecord(table.id)
        line(detached, "OPEN")

        assertFailsWith<org.example.project.infrastructure.errors.PosException> { write { lifecycle.completeDetached(detached) } }
        write { engine.driver.execute(null, "UPDATE t_order_item SET item_status = 'PAID' WHERE table_session_id = ?", 1) { bindLong(0, detached) } }
        write { lifecycle.completeDetached(detached) }

        assertTrue(sessionRecord(detached).completed)
        assertEquals(before, tableRecord(table.id))
        assertFalse(sessionRecord(current).completed)
        write { lifecycle.completeDetached(999_999) }
    }

    @Test
    fun `moveSession frees the source and occupies the target`() {
        val source = table()
        val target = table()
        val session = write { lifecycle.getOrCreate(source, owner()) }.second
        val mover = write { EcrTestSeeds.employee(engine.driver, UUID.randomUUID()) }

        write { lifecycle.moveSession(session.id, source.id, target.id, mover) }

        assertEquals(session.copy(tableId = target.id, tableNumber = target.tableNumber, employeeId = mover), sessionRecord(session.id))
        assertEquals(source, tableRecord(source.id))
        assertEquals(
            target.copy(tableStatus = TableStatus.OCCUPIED, currentSession = RTableSessionRef(session.id, mover, completed = false, isTraining = false)),
            tableRecord(target.id),
        )
    }

    @Test
    fun `lockRow serialises two transactions`() {
        val free = table()
        val session = write { lifecycle.getOrCreate(free, owner()) }.second
        val aLocked = CountDownLatch(1)

        val (aCommitting, bLocked) =
            runBlocking {
                val a =
                    async(Dispatchers.IO) {
                        engine.transactor.run(write = true) {
                            check(sessions.lockRow(session.id))
                            aLocked.countDown()
                            Thread.sleep(HOLD_MILLIS)
                            System.nanoTime()
                        }
                    }
                val b =
                    async(Dispatchers.IO) {
                        check(aLocked.await(10, TimeUnit.SECONDS)) { "A never locked" }
                        engine.transactor.run(write = true) {
                            check(sessions.lockRow(session.id))
                            System.nanoTime()
                        }
                    }
                a.await() to b.await()
            }

        assertTrue(bLocked >= aCommitting, "B took the session lock ${(aCommitting - bLocked) / 1_000_000} ms before A committed")
    }

    private companion object {
        const val HOLD_MILLIS = 300L
    }
}
