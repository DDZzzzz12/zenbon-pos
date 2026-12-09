package org.example.project.features.table

import app.cash.sqldelight.db.QueryResult
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.datetime.LocalDateTime
import org.example.project.core.domain.enums.rTable.TableStatus
import org.example.project.db.DatabaseEngine
import org.example.project.db.DbErrorKind
import org.example.project.db.EcrTestSeeds
import org.example.project.db.adapters.LocalDateTimeTextAdapter
import org.example.project.features.table.data.repository.RTableRepositoryImpl
import org.example.project.features.table.domain.models.RTableFilter
import org.example.project.features.table.domain.models.RTableRecord
import org.example.project.features.table.domain.models.RTableSessionRef
import org.example.project.features.table.domain.models.RTableValues
import org.example.project.features.table.domain.models.ReservableTableRecord
import org.example.project.features.table.domain.models.TablePositionChange
import org.example.project.features.table.domain.repository.RTableRepository
import org.example.project.money.Decimal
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
 * Behaviour [RTableRepositoryImpl] must show on every engine; each call runs in the engine's write transaction.
 *
 * The lock cases run two threads, each in its own `engine.transactor.run(write = true)`. Thread A locks a table,
 * then holds its transaction open for 300 ms; thread B starts once A holds the lock. On SQLite B's `BEGIN
 * IMMEDIATE` already waits behind A, so only the PostgreSQL leg exercises the row lock itself: there a lock
 * that took no row lock (a plain `SELECT`) lets B through at once and fails the ordering assertion.
 */
abstract class RTableRepositoryContract {
    abstract fun newEngine(): DatabaseEngine

    /** Cleanup that must run once the engine is closed (deleting a database file). */
    protected open fun afterEngineClosed() = Unit

    protected lateinit var engine: DatabaseEngine
    protected lateinit var repository: RTableRepositoryImpl

    private val clock = LocalDateTime(2030, 1, 1, 10, 0, 0, 0)
    protected var locationType = 0L
    protected lateinit var employee: UUID

    @BeforeEach
    fun setUpContract() {
        engine = newEngine()
        repository = RTableRepositoryImpl(engine) { clock }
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

    protected fun <T> write(block: () -> T): T = runBlocking { engine.transactor.run(write = true, block = block) }

    protected fun table(): Long = write { EcrTestSeeds.rTable(engine.driver, locationType) }

    private fun table(
        number: String,
        location: Long = locationType,
        status: String = "FREE",
        isActive: Boolean = true,
    ): Long = write { EcrTestSeeds.rTable(engine.driver, location, number, status, isActive = isActive) }

    /** Rewrites table [id]'s sync stamp (`created_at`). */
    private fun stamp(
        id: Long,
        at: LocalDateTime,
    ) = write {
        engine.driver.execute(null, "UPDATE r_table SET created_at = ? WHERE table_id = ?", 2) {
            bindString(0, LocalDateTimeTextAdapter.encode(at))
            bindLong(1, id)
        }
    }

    /** Changes a column of table [id] without changing its place in the sort: on Postgres the row moves behind the others in a heap scan. */
    private fun touch(id: Long) =
        write {
            engine.driver.execute(null, "UPDATE r_table SET assignment_priority = assignment_priority + 1 WHERE table_id = ?", 1) {
                bindLong(0, id)
            }
        }

    private fun session(
        tableId: Long,
        current: Boolean = true,
    ): Long =
        write {
            EcrTestSeeds.tableSession(engine.driver, tableId, employee).also { id ->
                if (current) EcrTestSeeds.setCurrentSession(engine.driver, tableId, id)
            }
        }

    private fun numbers(records: List<RTableRecord>) = records.map { it.tableNumber }

    /** Every column of table [id]'s row, as text, in schema order. */
    private fun row(id: Long): List<String?> =
        write {
            engine.driver
                .executeQuery(
                    null,
                    "SELECT table_id, table_number, seats, location_type_id, table_status, created_at, current_table_session_id, " +
                        "position_x, position_y, rotation, width, height, is_active, assignment_priority, is_system " +
                        "FROM r_table WHERE table_id = ?",
                    { cursor ->
                        check(cursor.next().value) { "table $id is missing" }
                        QueryResult.Value((0 until COLUMNS).map { cursor.getString(it) })
                    },
                    1,
                ) { bindLong(0, id) }
                .value
        }

    /**
     * A locks [lockedByA] and keeps its transaction open for 300 ms; B, once A holds the lock, locks [lockedByB].
     * Returns (the instant A's block ended and its commit began, the instant B's lock returned), in nanoseconds.
     */
    protected fun race(
        lockedByA: Long,
        lockedByB: Long,
    ): Pair<Long, Long> {
        val aLocked = CountDownLatch(1)
        return runBlocking {
            val a =
                async(Dispatchers.IO) {
                    engine.transactor.run(write = true) {
                        check(repository.lockRow(lockedByA))
                        aLocked.countDown()
                        Thread.sleep(HOLD_MILLIS)
                        System.nanoTime()
                    }
                }
            val b =
                async(Dispatchers.IO) {
                    check(aLocked.await(10, TimeUnit.SECONDS)) { "A never locked" }
                    engine.transactor.run(write = true) {
                        check(repository.lockRow(lockedByB))
                        System.nanoTime()
                    }
                }
            a.await() to b.await()
        }
    }

    @Test
    fun `count counts every table and deleteAll removes them`() {
        val before = write { repository.count() }
        table()
        table()
        assertEquals(before + 2, write { repository.count() })

        write { repository.deleteAll() }

        assertEquals(0L, write { repository.count() })
    }

    @Test
    fun `deleteAll refuses while a session still references a table`() {
        session(table())

        assertFailsWith<Exception> { write { repository.deleteAll() } }
    }

    @Test
    fun `lockRow returns true for a table and false for an unknown id`() {
        val id = table()

        assertTrue(write { repository.lockRow(id) })
        assertFalse(write { repository.lockRow(999_999) })
    }

    @Test
    fun `lockRow changes no column`() {
        val id = table()
        write {
            val session = EcrTestSeeds.tableSession(engine.driver, id, employee)
            EcrTestSeeds.setCurrentSession(engine.driver, id, session)
            engine.driver.execute(
                null,
                "UPDATE r_table SET table_status = 'OCCUPIED', seats = 4, position_x = 1.5, position_y = 2.25, rotation = 90.0, " +
                    "width = 3.0, height = 0.5, assignment_priority = 7 WHERE table_id = ?",
                1,
            ) { bindLong(0, id) }
        }
        val before = row(id)

        write { repository.lockRow(id) }

        assertEquals(before, row(id))
    }

    @Test
    fun `two transactions locking one table run one after the other`() {
        val id = table()

        val (aCommitting, bLocked) = race(id, id)

        assertTrue(bLocked >= aCommitting, "B took the lock ${(aCommitting - bLocked) / 1_000_000} ms before A committed")
    }

    @Test
    fun `current_table_session_id must reference a session`() {
        val id = table()

        val failure = runCatching { write { EcrTestSeeds.setCurrentSession(engine.driver, id, 999_999) } }.exceptionOrNull()

        assertEquals(DbErrorKind.FOREIGN_KEY_VIOLATION, failure?.let { engine.errors.kindOf(it) }, "got $failure")
    }

    @Test
    fun `findById returns every field with its location type and current session`() {
        val id = table("F1")
        val sessionId = session(id)
        val stampedAt = LocalDateTime(2031, 2, 3, 4, 5, 6, 789_012_000)
        write {
            engine.driver.execute(null, "UPDATE table_session SET completed = ?, is_training = ? WHERE table_session_id = ?", 3) {
                bindBoolean(0, true)
                bindBoolean(1, true)
                bindLong(2, sessionId)
            }
            engine.driver.execute(
                null,
                "UPDATE r_table SET table_status = 'OCCUPIED', seats = 4, position_x = ?, position_y = ?, rotation = ?, width = ?, " +
                    "height = ?, assignment_priority = 7, is_system = ?, created_at = ? WHERE table_id = ?",
                8,
            ) {
                bindDouble(0, 0.1f.toDouble())
                bindDouble(1, 1234.5677f.toDouble())
                bindDouble(2, 90.0f.toDouble())
                bindDouble(3, 7.25f.toDouble())
                bindDouble(4, 0.5f.toDouble())
                bindBoolean(5, true)
                bindString(6, LocalDateTimeTextAdapter.encode(stampedAt))
                bindLong(7, id)
            }
        }
        val name = write { locationTypeName(locationType) }

        val read = assertNotNull(write { repository.findById(id) })

        assertEquals(
            RTableRecord(
                id = id,
                tableNumber = "F1",
                seats = 4,
                locationTypeId = locationType,
                locationTypeName = name,
                locationTypeEnglishName = name,
                locationTypeChineseName = name,
                isVirtual = false,
                isTakeaway = false,
                tableStatus = TableStatus.OCCUPIED,
                updatedAt = stampedAt,
                // A completed current session is still reported, as the entity reference did.
                currentSession = RTableSessionRef(sessionId, employee, completed = true, isTraining = true),
                positionX = 0.1f,
                positionY = 1234.5677f,
                rotation = 90.0f,
                width = 7.25f,
                height = 0.5f,
                isActive = true,
                assignmentPriority = 7,
                isSystem = true,
            ),
            read,
        )
        assertEquals(read, write { repository.findByNumber("F1") })
        assertNull(write { repository.findById(id + 1000) })
        assertNull(write { repository.findByNumber("f1") })
    }

    @Test
    fun `a table without session or geometry reads nulls`() {
        val id = table("N1")

        val read = assertNotNull(write { repository.findById(id) })

        assertNull(read.currentSession)
        assertNull(read.seats)
        assertNull(read.positionX)
        assertNull(read.height)
        assertEquals(TableStatus.FREE, read.tableStatus)
        assertEquals(LocalDateTime(2030, 1, 1, 0, 0, 0, 0), read.updatedAt)
    }

    @Test
    fun `list filters status, location type and inactive, ordered by table_id`() {
        val other = write { EcrTestSeeds.locationType(engine.driver) }
        val a = table("L1", status = "OCCUPIED")
        val b = table("L2", location = other)
        val c = table("L3", isActive = false)
        val d = table("L4", location = other, status = "OCCUPIED")
        touch(a)

        fun ids(filter: RTableFilter) = write { repository.list(filter, null, null) }.map { it.id }

        assertEquals(listOf(a, b, d), ids(RTableFilter()))
        assertEquals(listOf(a, b, c, d), ids(RTableFilter(includeInactive = true)))
        assertEquals(listOf(a, d), ids(RTableFilter(status = TableStatus.OCCUPIED)))
        assertEquals(listOf(b, d), ids(RTableFilter(locationTypeId = other)))
        assertEquals(listOf(d), ids(RTableFilter(TableStatus.OCCUPIED, other)))
        assertEquals(listOf(c), ids(RTableFilter(TableStatus.FREE, locationType, includeInactive = true)))
        assertTrue(ids(RTableFilter(status = TableStatus.RESERVED)).isEmpty())
    }

    @Test
    fun `list applies limit only when offset is null or positive`() {
        val first = table("P1")
        val second = table("P2")
        val third = table("P3")
        touch(first)
        val all = RTableFilter()

        fun ids(
            limit: Int?,
            offset: Int?,
        ) = write { repository.list(all, limit, offset) }.map { it.id }

        val everything = listOf(first, second, third)
        assertEquals(everything, ids(1, 0))
        assertEquals(listOf(second), ids(1, 1))
        assertEquals(listOf(first), ids(1, null))
        assertEquals(listOf(second, third), ids(null, 1))
        assertEquals(everything, ids(1, -1))
        assertEquals(everything, ids(-1, null))
        assertEquals(listOf(second, third), ids(-1, 1))
    }

    @Test
    fun `updatedAfter is strict and drops virtual location types`() {
        val virtual = write { EcrTestSeeds.locationType(engine.driver, isVirtual = true) }
        val takeaway = write { EcrTestSeeds.locationType(engine.driver, isTakeaway = true) }
        val since = LocalDateTime(2031, 1, 1, 12, 0, 0, 0)
        val later = LocalDateTime(2031, 1, 1, 12, 0, 0, 1_000)
        val exact = table("U1")
        val after = table("U2")
        val before = table("U3")
        val virtualAfter = table("U4", location = virtual)
        val takeawayAfter = table("U5", location = takeaway)
        val inactiveAfter = table("U6", isActive = false)
        stamp(exact, since)
        stamp(before, LocalDateTime(2031, 1, 1, 11, 59, 59, 999_999_000))
        listOf(virtualAfter, takeawayAfter, inactiveAfter).forEach { stamp(it, later) }
        // Stamped last: on Postgres the row moves behind the others in a heap scan.
        stamp(after, later)

        assertEquals(listOf(after, takeawayAfter, inactiveAfter), write { repository.updatedAfter(since) }.map { it.id })
        assertTrue(write { repository.updatedAfter(later) }.isEmpty())
    }

    @Test
    fun `search is a case-sensitive literal substring, exact then prefix then rest, then limit`() {
        val virtual = write { EcrTestSeeds.locationType(engine.driver, isVirtual = true) }
        // Inserted against the sort: the id order is XA1, BA1, a1, A10, A1.
        val xa1 = table("XA1", isActive = false)
        val ba1 = table("BA1")
        table("a1")
        table("A10")
        val a1 = table("A1")
        table("A1V", location = virtual)
        // On Postgres a heap scan now reads BA1, A1, XA1 last, in that order, against the id order.
        touch(ba1)
        touch(a1)
        touch(xa1)

        fun search(
            query: String,
            limit: Int = 10,
            includeInactive: Boolean = false,
        ) = numbers(write { repository.search(query, limit, includeInactive) })

        assertEquals(listOf("A1", "A10", "BA1"), search("A1"))
        assertEquals(listOf("A1", "A10"), search("A1", limit = 2))
        assertEquals(listOf("A1", "A10", "XA1", "BA1"), search("A1", includeInactive = true))
        assertEquals(listOf("a1"), search("a1"))
        assertTrue(search("%").isEmpty())
        assertTrue(search("A_").isEmpty())
        assertEquals(listOf("A10"), search("10"))
    }

    @Test
    fun `openAmounts sums OPEN lines per session exactly`() {
        val (first, second, third) = seedOpenAmounts()

        val amounts = write { repository.openAmounts(listOf(first, second, third)) }

        assertEquals(setOf(first, second), amounts.keys, "a session without an OPEN line is absent")
        assertEquals("0.3000", amounts.getValue(first).toPlainString())
        assertEquals("100000000000.0000", amounts.getValue(second).toPlainString())
        assertEquals(mapOf(second to Decimal.parse("100000000000.0000")), write { repository.openAmounts(listOf(second)) })
        assertTrue(write { repository.openAmounts(emptyList()) }.isEmpty())
    }

    @Test
    fun `reservable reads keep slice 2's contract`() {
        val virtual = write { EcrTestSeeds.locationType(engine.driver, isVirtual = true) }
        val takeaway = write { EcrTestSeeds.locationType(engine.driver, isTakeaway = true) }
        val seated = table("R1")
        val inactive = table("R2", isActive = false)
        val unseated = table("R3")
        val virtualTable = table("R4", location = virtual)
        val takeawayTable = table("R5", location = takeaway)
        val second = table("R6")
        write {
            engine.driver.execute(null, "UPDATE r_table SET seats = 4 WHERE table_id <> ?", 1) { bindLong(0, unseated) }
            engine.driver.execute(null, "UPDATE r_table SET assignment_priority = 3 WHERE table_id = ?", 1) { bindLong(0, seated) }
        }
        session(second)
        session(seated, current = false)
        val name = write { locationTypeName(locationType) }
        val virtualName = write { locationTypeName(virtual) }

        val reservable = write { repository.reservableTables() }

        assertEquals(
            listOf(
                ReservableTableRecord(seated, "R1", 4, true, locationType, name, false, 3),
                ReservableTableRecord(second, "R6", 4, true, locationType, name, false, 0),
            ),
            reservable,
        )
        assertEquals(setOf(second), write { repository.tableIdsWithCurrentSession() })
        val byIds = write { repository.reservableTablesByIds(listOf(virtualTable, inactive, unseated, takeawayTable, 999_999, inactive)) }
        assertEquals(listOf(inactive, unseated, virtualTable, takeawayTable), byIds.keys.toList())
        assertEquals(ReservableTableRecord(virtualTable, "R4", 4, true, virtual, virtualName, true, 0), byIds[virtualTable])
        assertEquals(ReservableTableRecord(inactive, "R2", 4, false, locationType, name, false, 0), byIds[inactive])
        assertNull(byIds.getValue(unseated).seats)
        assertTrue(byIds.getValue(takeawayTable).virtualOrTakeaway)
        assertTrue(write { repository.reservableTablesByIds(emptyList()) }.isEmpty())
    }

    private fun values(
        number: String,
        location: Long = locationType,
    ) = RTableValues(
        tableNumber = number,
        seats = 4,
        locationTypeId = location,
        tableStatus = TableStatus.FREE,
        positionX = 0.1f,
        positionY = 1234.5677f,
        rotation = 90.0f,
        width = 7.25f,
        height = 0.5f,
        assignmentPriority = 3,
    )

    @Test
    fun `create then findById returns every field`() {
        val name = write { locationTypeName(locationType) }

        val created = write { repository.create(values("C1")) }

        assertEquals(
            RTableRecord(
                id = created.id,
                tableNumber = "C1",
                seats = 4,
                locationTypeId = locationType,
                locationTypeName = name,
                locationTypeEnglishName = name,
                locationTypeChineseName = name,
                isVirtual = false,
                isTakeaway = false,
                tableStatus = TableStatus.FREE,
                updatedAt = clock,
                currentSession = null,
                positionX = 0.1f,
                positionY = 1234.5677f,
                rotation = 90.0f,
                width = 7.25f,
                height = 0.5f,
                isActive = true,
                assignmentPriority = 3,
                isSystem = false,
            ),
            created,
        )
        assertEquals(created, write { repository.findById(created.id) })

        val bare =
            write {
                repository.create(
                    RTableValues("C2", null, locationType, TableStatus.FREE, null, null, null, null, null, 0),
                    isSystem = true,
                )
            }
        assertTrue(bare.id > created.id)
        assertTrue(bare.isSystem)
        assertNull(bare.seats)
        assertNull(bare.positionX)
        assertNull(bare.height)
        assertEquals(bare, write { repository.findById(bare.id) })
    }

    @Test
    fun `a duplicate table number is a UNIQUE_VIOLATION`() {
        write { repository.create(values("D1")) }

        val failure = runCatching { write { repository.create(values("D1")) } }.exceptionOrNull()

        assertEquals(DbErrorKind.UNIQUE_VIOLATION, failure?.let { engine.errors.kindOf(it) }, "got $failure")
    }

    @Test
    fun `update writes the values whole and stamps created_at`() {
        val other = write { EcrTestSeeds.locationType(engine.driver, isTakeaway = true) }
        val id = table("W1")
        val sessionId = session(id)
        val otherName = write { locationTypeName(other) }
        val changed =
            RTableValues(
                tableNumber = "W2",
                seats = null,
                locationTypeId = other,
                tableStatus = TableStatus.OCCUPIED,
                positionX = 5.5f,
                positionY = null,
                rotation = -45.0f,
                width = null,
                height = 2.0f,
                assignmentPriority = 9,
            )

        val updated = assertNotNull(write { repository.update(id, changed) })

        assertEquals(
            RTableRecord(
                id = id,
                tableNumber = "W2",
                seats = null,
                locationTypeId = other,
                locationTypeName = otherName,
                locationTypeEnglishName = otherName,
                locationTypeChineseName = otherName,
                isVirtual = false,
                isTakeaway = true,
                tableStatus = TableStatus.OCCUPIED,
                updatedAt = clock,
                // The session pointer, is_active and is_system are not part of the values and stay.
                currentSession = RTableSessionRef(sessionId, employee, completed = false, isTraining = false),
                positionX = 5.5f,
                positionY = null,
                rotation = -45.0f,
                width = null,
                height = 2.0f,
                isActive = true,
                assignmentPriority = 9,
                isSystem = false,
            ),
            updated,
        )
        assertEquals(updated, write { repository.findById(id) })
        assertNull(write { repository.update(999_999, changed) })
    }

    @Test
    fun `updatePositions counts only existing tables`() {
        val a = table("Q1")
        val b = table("Q2")
        val untouched = table("Q3")
        val before = assertNotNull(write { repository.findById(untouched) })

        val count =
            write {
                repository.updatePositions(
                    listOf(
                        TablePositionChange(a, 1.0f, 2.0f, 3.0f, 4.0f, 5.0f),
                        TablePositionChange(999_999, 1.0f, 1.0f, 1.0f, 1.0f, 1.0f),
                        TablePositionChange(b, null, 0.25f, null, 8.0f, null),
                    ),
                )
            }

        assertEquals(2, count)
        val first = assertNotNull(write { repository.findById(a) })
        assertEquals(listOf(1.0f, 2.0f, 3.0f, 4.0f, 5.0f), listOf(first.positionX, first.positionY, first.rotation, first.width, first.height))
        assertEquals(clock, first.updatedAt)
        assertEquals("Q1", first.tableNumber)
        val second = assertNotNull(write { repository.findById(b) })
        assertEquals(listOf(null, 0.25f, null, 8.0f, null), listOf(second.positionX, second.positionY, second.rotation, second.width, second.height))
        assertEquals(clock, second.updatedAt)
        assertEquals(before, write { repository.findById(untouched) })
        assertEquals(0, write { repository.updatePositions(emptyList()) })
    }

    @Test
    fun `deactivate keeps the row`() {
        val id = table("X1")

        assertTrue(write { repository.deactivate(id) })

        val read = assertNotNull(write { repository.findById(id) })
        assertFalse(read.isActive)
        assertEquals(clock, read.updatedAt)
        assertEquals("X1", read.tableNumber)
        assertFalse(write { repository.deactivate(999_999) })
    }

    @Test
    fun `markSystem`() {
        val id = table("M1")
        val before = assertNotNull(write { repository.findById(id) })

        assertTrue(write { repository.markSystem(id) })

        // Only the flag changes: the sync stamp stays, as the entity write left it.
        assertEquals(before.copy(isSystem = true), write { repository.findById(id) })
        assertFalse(write { repository.markSystem(999_999) })
    }

    @Test
    fun `firstByLocationType returns the lowest id`() {
        val other = write { EcrTestSeeds.locationType(engine.driver) }
        val empty = write { EcrTestSeeds.locationType(engine.driver) }
        table("B0")
        val first = table("B1", location = other)
        table("B2", location = other)
        // On Postgres a heap scan now reads B2 before B1.
        touch(first)

        assertEquals(first, write { repository.firstByLocationType(other) }?.id)
        assertNull(write { repository.firstByLocationType(empty) })
    }

    /**
     * Three sessions: the first has OPEN 0.1000 + 0.2000, PAID 5.0000 and CANCELLED 1.0000 (open 0.3000; a
     * SQL SUM over SQLite's TEXT was measured to read 0.3, which fails the 0.3000 assertion); the second OPEN 99999999999.9999 + 0.0001
     * (open 100000000000.0000); the third only a PAID line (no open amount). Returns their ids.
     */
    protected fun seedOpenAmounts(): Triple<Long, Long, Long> =
        write {
            val driver = engine.driver
            val product = EcrTestSeeds.product(driver, EcrTestSeeds.productCategory(driver))
            val vat = EcrTestSeeds.vat(driver, "OA")
            val sessions = List(3) { EcrTestSeeds.tableSession(driver, EcrTestSeeds.rTable(driver, locationType), employee) }

            fun line(
                session: Long,
                price: String,
                status: String = "OPEN",
            ) = EcrTestSeeds.orderItem(driver, session, product, vat, finalPrice = price, itemStatus = status)

            line(sessions[0], "0.1000")
            line(sessions[1], "99999999999.9999")
            line(sessions[0], "5.0000", "PAID")
            line(sessions[0], "0.2000")
            line(sessions[2], "7.0000", "PAID")
            line(sessions[0], "1.0000", "CANCELLED")
            line(sessions[1], "0.0001")
            Triple(sessions[0], sessions[1], sessions[2])
        }

    private fun locationTypeName(id: Long): String =
        engine.driver
            .executeQuery(null, "SELECT location_types.\"name\" FROM location_types WHERE id = ?", { cursor ->
                cursor.next()
                QueryResult.Value(requireNotNull(cursor.getString(0)))
            }, 1) { bindLong(0, id) }
            .value

    @Test
    fun `occupy and reset write status and session pointer but not the sync stamp`() {
        val id = table()
        val session = write { EcrTestSeeds.tableSession(engine.driver, id, employee) }
        val before = row(id)

        assertTrue(write { repository.occupy(id, session) })
        val occupied = row(id)
        assertEquals("OCCUPIED", occupied[4])
        assertEquals(session.toString(), occupied[6])
        assertEquals(before.filterIndexed { i, _ -> i != 4 && i != 6 }, occupied.filterIndexed { i, _ -> i != 4 && i != 6 })

        assertTrue(write { repository.reset(id) })
        assertEquals(before, row(id))
        assertFalse(write { repository.occupy(999_999, session) })
        assertFalse(write { repository.reset(999_999) })
    }

    @Test
    fun `touch stamps the sync column and nothing else`() {
        val id = table()
        stamp(id, LocalDateTime(2029, 1, 1, 0, 0, 0, 0))
        val before = row(id)

        assertTrue(write { repository.touch(id) })

        assertEquals(clock, tableRecordUpdatedAt(id))
        val after = row(id)
        assertEquals(before.filterIndexed { i, _ -> i != 5 }, after.filterIndexed { i, _ -> i != 5 })
        assertFalse(write { repository.touch(999_999) })
    }

    private fun tableRecordUpdatedAt(id: Long): LocalDateTime = assertNotNull(write { repository.findById(id) }).updatedAt

    private companion object {
        const val COLUMNS = 15
        const val HOLD_MILLIS = 300L
    }

    @Test
    fun `byIds returns the existing tables by id`() {
        val first = table("BYID-1")
        val second = table("BYID-2")
        touch(first)

        assertEquals(listOf(first, second), write { repository.byIds(listOf(second, first, second + 1000, first)) }.map { it.id })
        assertEquals(write { repository.findById(second) }, write { repository.byIds(listOf(second)) }.single())
        assertEquals(emptyList(), write { repository.byIds(emptyList()) })
    }

    /** The repository the Z-Bon closing cases run against: the record implementation, unless a leg swaps in another. */
    protected open fun closingRepository(engine: DatabaseEngine): RTableRepository = RTableRepositoryImpl(engine) { clock }

    @Test
    fun `closing closingCandidateIds is every table with a session or not FREE plus the given open-session tables, by id`() {
        val withSession = table("CC-1")
        session(withSession)
        val occupied = table("CC-2", status = "OCCUPIED")
        val free = table("CC-3")
        val orphanTarget = table("CC-4")
        val reserved = table("CC-5", status = "RESERVED")
        val completedCurrent = table("CC-6")
        val completed = session(completedCurrent)
        write { engine.driver.execute(null, "UPDATE table_session SET completed = TRUE WHERE table_session_id = ?", 1) { bindLong(0, completed) } }
        // Changes the first table last, so on PostgreSQL its row moves behind the others in a heap scan.
        touch(withSession)

        val closing = closingRepository(engine)

        assertEquals(
            listOf(withSession, occupied, orphanTarget, reserved, completedCurrent),
            write { closing.closingCandidateIds(listOf(orphanTarget, occupied, orphanTarget, free + 1000)) },
        )
        assertEquals(listOf(withSession, occupied, reserved, completedCurrent), write { closing.closingCandidateIds(emptyList()) })
    }

    @Test
    fun `closing closingCandidateIds chunks the open-session tables past 500 ids`() {
        val tables = write { (1..1_001).map { EcrTestSeeds.rTable(engine.driver, locationType) } }
        val unrelated = table("CC-FREE")

        val ids = write { closingRepository(engine).closingCandidateIds(tables.reversed() + tables.take(3) + (unrelated + 1000)) }

        assertEquals(tables.sorted(), ids)
    }
}
