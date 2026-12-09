package org.example.project.features.reservation

import kotlinx.coroutines.runBlocking
import kotlinx.datetime.LocalDate
import kotlinx.datetime.LocalDateTime
import kotlinx.datetime.LocalTime
import org.example.project.core.domain.enums.reservation.ReservationStatus
import org.example.project.db.DatabaseEngine
import org.example.project.db.DbErrorKind
import org.example.project.db.EcrTestSeeds
import org.example.project.features.reservation.data.repository.ReservationRepositoryImpl
import org.example.project.features.reservation.data.repository.ReservationTableAssignmentRepositoryImpl
import org.example.project.features.reservation.domain.models.NewReservation
import org.example.project.features.reservation.domain.models.ReservationChange
import org.example.project.features.reservation.domain.repository.ReservationTableAssignmentRepository
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import java.util.UUID
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

/** Behaviour [ReservationTableAssignmentRepositoryImpl] must show on every engine; each call runs in the engine's write transaction. */
abstract class ReservationTableAssignmentRepositoryContract {
    abstract fun newEngine(): DatabaseEngine

    /** Cleanup that must run once the engine is closed (deleting a database file). */
    protected open fun afterEngineClosed() = Unit

    private lateinit var engine: DatabaseEngine
    private lateinit var repository: ReservationTableAssignmentRepository
    private lateinit var reservations: ReservationRepositoryImpl
    private lateinit var employee: UUID
    private var locationType = 0L

    private val clock = LocalDateTime(2030, 1, 1, 10, 30, 0, 123_456_000)
    private val march20 = LocalDate(2026, 3, 20)

    @BeforeEach
    fun setUpContract() {
        engine = newEngine()
        repository = ReservationTableAssignmentRepositoryImpl(engine) { clock }
        reservations = ReservationRepositoryImpl(engine) { clock }
        employee = write { EcrTestSeeds.employee(engine.driver, UUID.randomUUID()) }
        locationType = write { EcrTestSeeds.locationType(engine.driver) }
    }

    @AfterEach
    fun closeEngine() {
        engine.close()
        afterEngineClosed()
    }

    private fun <T> write(block: () -> T): T = runBlocking { engine.transactor.run(write = true, block = block) }

    private fun table(): Long = write { EcrTestSeeds.rTable(engine.driver, locationType) }

    /** A reservation on [date] at [time] lasting [duration] minutes (null: none stored), in [status]. */
    private fun reservation(
        time: LocalTime = LocalTime(19, 0),
        duration: Int? = 120,
        status: ReservationStatus = ReservationStatus.CONFIRMED,
        date: LocalDate = march20,
    ): Long =
        write {
            val created =
                reservations.create(
                    NewReservation(null, "Guest", null, 2, date, time, duration, null, employee, 1, null, null),
                )
            if (status != ReservationStatus.CONFIRMED) {
                reservations.update(
                    created.id,
                    ReservationChange(null, "Guest", null, 2, date, time, duration, null, status, null, 1, null, null),
                )
            }
            created.id
        }

    /** A reservation as [reservation] with one assigned table; returns the table id. */
    private fun bookedTable(
        time: LocalTime = LocalTime(19, 0),
        duration: Int? = 120,
        status: ReservationStatus = ReservationStatus.CONFIRMED,
        date: LocalDate = march20,
    ): Long {
        val tableId = table()
        val reservationId = reservation(time, duration, status, date)
        write { repository.create(reservationId, tableId, 1, employee) }
        return tableId
    }

    private fun occupied(
        start: LocalTime,
        end: LocalTime,
        exclude: Long? = null,
        defaultDuration: Int = 120,
    ): Set<Long> = write { repository.getOccupiedTableIds(march20, start, end, exclude, defaultDuration) }

    @Test
    fun `create round-trips every field`() {
        val reservationId = reservation()
        val tableId = table()
        val created = write { repository.create(reservationId, tableId, 2, employee) }
        assertEquals(reservationId, created.reservationId)
        assertEquals(tableId, created.tableId)
        assertEquals(2, created.groupNumber)
        assertEquals(employee, created.assignedBy)
        assertEquals(clock, created.assignedAt)
        assertEquals(listOf(created), write { repository.listByReservation(reservationId) })
    }

    @Test
    fun `a second assignment of one table to one reservation violates the unique index`() {
        val reservationId = reservation()
        val tableId = table()
        write { repository.create(reservationId, tableId, 1, employee) }
        val failure = assertFailsWith<Throwable> { write { repository.create(reservationId, tableId, 2, employee) } }
        assertEquals(DbErrorKind.UNIQUE_VIOLATION, engine.errors.kindOf(failure))
    }

    @Test
    fun `listByReservation and listByReservations return assignments in id order, grouped by reservation`() {
        val first = reservation()
        val second = reservation()
        val none = reservation()
        val (t1, t2, t3) = listOf(table(), table(), table())
        // interleaved, so grouping and order cannot come from insertion per reservation
        val a1 = write { repository.create(first, t3, 1, employee) }
        val a2 = write { repository.create(second, t1, 1, employee) }
        val a3 = write { repository.create(first, t1, 2, employee) }
        val a4 = write { repository.create(first, t2, 1, employee) }
        assertEquals(listOf(a1, a3, a4), write { repository.listByReservation(first) })
        assertEquals(
            mapOf(first to listOf(a1, a3, a4), second to listOf(a2)),
            write { repository.listByReservations(listOf(second, none, first, first)) },
        )
        assertEquals(emptyMap(), write { repository.listByReservations(emptyList()) })
    }

    @Test
    fun `getOccupiedTableIds counts live reservations whose window overlaps`() {
        val confirmed = bookedTable(time = LocalTime(18, 0))
        val seated = bookedTable(time = LocalTime(19, 30), status = ReservationStatus.SEATED)
        bookedTable(status = ReservationStatus.CANCELLED)
        bookedTable(status = ReservationStatus.NO_SHOW)
        bookedTable(status = ReservationStatus.COMPLETED)
        bookedTable(date = LocalDate(2026, 3, 21))
        bookedTable(time = LocalTime(21, 0))
        assertEquals(setOf(confirmed, seated), occupied(LocalTime(19, 0), LocalTime(21, 0)))
    }

    @Test
    fun `getOccupiedTableIds leaves out the excluded reservation`() {
        val tableId = table()
        val excluded = reservation()
        write { repository.create(excluded, tableId, 1, employee) }
        val other = bookedTable()
        assertEquals(setOf(other), occupied(LocalTime(19, 0), LocalTime(21, 0), exclude = excluded))
        assertEquals(setOf(tableId, other), occupied(LocalTime(19, 0), LocalTime(21, 0)))
    }

    @Test
    fun `a reservation without a duration lasts the default`() {
        val tableId = bookedTable(time = LocalTime(18, 0), duration = null)
        assertTrue(occupied(LocalTime(18, 45), LocalTime(19, 0), defaultDuration = 30).isEmpty())
        assertEquals(setOf(tableId), occupied(LocalTime(18, 45), LocalTime(19, 0), defaultDuration = 120))
    }

    @Test
    fun `a window running past midnight ends at 23 59`() {
        val tableId = bookedTable(time = LocalTime(22, 30), duration = 120)
        assertEquals(setOf(tableId), occupied(LocalTime(23, 58), LocalTime(23, 59)))
        assertTrue(occupied(LocalTime(23, 59), LocalTime(23, 59)).isEmpty())
    }

    @Test
    fun `a window ending when the next starts does not overlap it`() {
        bookedTable(time = LocalTime(18, 0), duration = 120)
        assertTrue(occupied(LocalTime(20, 0), LocalTime(22, 0)).isEmpty())
    }

    @Test
    fun `deleteByReservation removes that reservation's assignments and returns the count`() {
        val first = reservation()
        val second = reservation()
        val (t1, t2) = listOf(table(), table())
        write { repository.create(first, t1, 1, employee) }
        write { repository.create(first, t2, 1, employee) }
        val kept = write { repository.create(second, t1, 1, employee) }
        assertEquals(2, write { repository.deleteByReservation(first) })
        assertEquals(0, write { repository.deleteByReservation(first) })
        assertEquals(listOf(kept), write { repository.listByReservation(second) })
    }
}
