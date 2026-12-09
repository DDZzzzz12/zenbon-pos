package org.example.project.features.reservation

import kotlinx.coroutines.runBlocking
import kotlinx.datetime.LocalDate
import kotlinx.datetime.LocalDateTime
import kotlinx.datetime.LocalTime
import org.example.project.core.domain.enums.reservation.ReservationStatus
import org.example.project.db.DatabaseEngine
import org.example.project.db.EcrTestSeeds
import org.example.project.features.reservation.data.repository.ReservationRepositoryImpl
import org.example.project.features.reservation.domain.models.NewReservation
import org.example.project.features.reservation.domain.models.ReservationChange
import org.example.project.features.reservation.domain.models.ReservationRecord
import org.example.project.features.reservation.domain.repository.ReservationRepository
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import java.util.UUID
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Behaviour [ReservationRepositoryImpl] must show on every engine; each call runs in the engine's write transaction. */
abstract class ReservationRepositoryContract {
    abstract fun newEngine(): DatabaseEngine

    /** Cleanup that must run once the engine is closed (deleting a database file). */
    protected open fun afterEngineClosed() = Unit

    private lateinit var engine: DatabaseEngine
    private lateinit var repository: ReservationRepository
    private lateinit var employee: UUID

    private var clock = LocalDateTime(2030, 1, 1, 10, 30, 0, 123_456_000)

    @BeforeEach
    fun setUpContract() {
        engine = newEngine()
        repository = ReservationRepositoryImpl(engine) { clock }
        employee = write { EcrTestSeeds.employee(engine.driver, UUID.randomUUID()) }
    }

    @AfterEach
    fun closeEngine() {
        engine.close()
        afterEngineClosed()
    }

    private fun <T> write(block: () -> T): T = runBlocking { engine.transactor.run(write = true, block = block) }

    private val march20 = LocalDate(2026, 3, 20)

    private fun new(
        guestName: String = "Guest",
        date: LocalDate = march20,
        time: LocalTime = LocalTime(19, 0),
        guestPhone: String? = null,
        customerId: UUID? = null,
    ) = NewReservation(
        customerId = customerId,
        guestName = guestName,
        guestPhone = guestPhone,
        partySize = 2,
        reservationDate = date,
        reservationTime = time,
        durationMinutes = null,
        notes = null,
        createdBy = employee,
        tableGroups = 1,
        maxTablesPerGroup = null,
        locationPreference = null,
    )

    private fun add(
        guestName: String = "Guest",
        date: LocalDate = march20,
        time: LocalTime = LocalTime(19, 0),
        guestPhone: String? = null,
    ): ReservationRecord = write { repository.create(new(guestName, date, time, guestPhone)) }

    private fun ReservationRecord.change(
        time: LocalTime = reservationTime,
        status: ReservationStatus = this.status,
        updatedBy: UUID? = this.updatedBy,
    ) = ReservationChange(
        customerId = customerId,
        guestName = guestName,
        guestPhone = guestPhone,
        partySize = partySize,
        reservationDate = reservationDate,
        reservationTime = time,
        durationMinutes = durationMinutes,
        notes = notes,
        status = status,
        updatedBy = updatedBy,
        tableGroups = tableGroups,
        maxTablesPerGroup = maxTablesPerGroup,
        locationPreference = locationPreference,
    )

    @Test
    fun `create round-trips every field and stores the reservation as CONFIRMED`() {
        val customer = write { EcrTestSeeds.customer(engine.driver) }
        val created =
            write {
                repository.create(
                    NewReservation(
                        customerId = customer,
                        guestName = "Anna Schmidt",
                        guestPhone = "0170123",
                        partySize = 6,
                        reservationDate = march20,
                        reservationTime = LocalTime(19, 0),
                        durationMinutes = 90,
                        notes = "Window",
                        createdBy = employee,
                        tableGroups = 2,
                        maxTablesPerGroup = 3,
                        locationPreference = "Terrasse",
                    ),
                )
            }
        val found = assertNotNull(write { repository.findById(created.id) })
        assertEquals(created, found)
        assertEquals(customer, found.customerId)
        assertEquals("Anna Schmidt", found.guestName)
        assertEquals("0170123", found.guestPhone)
        assertEquals(6, found.partySize)
        assertEquals(LocalDate(2026, 3, 20), found.reservationDate)
        assertEquals(LocalTime(19, 0), found.reservationTime)
        assertEquals(90, found.durationMinutes)
        assertEquals(ReservationStatus.CONFIRMED, found.status)
        assertEquals("Window", found.notes)
        assertEquals(employee, found.createdBy)
        assertNull(found.updatedBy)
        assertEquals(clock, found.createdAt)
        assertEquals(clock, found.updatedAt)
        assertEquals(2, found.tableGroups)
        assertEquals(3, found.maxTablesPerGroup)
        assertEquals("Terrasse", found.locationPreference)
    }

    @Test
    fun `create keeps null optional fields null`() {
        val created = add()
        val found = assertNotNull(write { repository.findById(created.id) })
        assertNull(found.customerId)
        assertNull(found.guestPhone)
        assertNull(found.durationMinutes)
        assertNull(found.notes)
        assertNull(found.maxTablesPerGroup)
        assertNull(found.locationPreference)
        assertNull(write { repository.findById(9999) })
    }

    @Test
    fun `listByDate is ordered by time, then id`() {
        val late = add("late", time = LocalTime(20, 0))
        val first = add("first", time = LocalTime(19, 0))
        val early = add("early", time = LocalTime(18, 0))
        add("other day", date = LocalDate(2026, 3, 21), time = LocalTime(17, 0))
        // Moved to 19:00 after `first`: same time, lower id. An update moves the row to the end of a
        // PostgreSQL heap, so only the id tie-break returns it before `first`.
        val moved = assertNotNull(write { repository.update(late.id, late.change(time = LocalTime(19, 0))) })
        val ids = write { repository.listByDate(march20, null, null, 0) }.map { it.id }
        assertEquals(listOf(early.id, moved.id, first.id), ids)
    }

    @Test
    fun `listByDate filters by status`() {
        val confirmed = add("confirmed", time = LocalTime(18, 0))
        val seated = add("seated", time = LocalTime(19, 0))
        write { repository.update(seated.id, seated.change(status = ReservationStatus.SEATED)) }
        assertEquals(listOf(seated.id), write { repository.listByDate(march20, ReservationStatus.SEATED, null, 0) }.map { it.id })
        assertEquals(listOf(confirmed.id), write { repository.listByDate(march20, ReservationStatus.CONFIRMED, null, 0) }.map { it.id })
        assertTrue(write { repository.listByDate(march20, ReservationStatus.NO_SHOW, null, 0) }.isEmpty())
    }

    @Test
    fun `listByDate pages with limit and offset`() {
        add("c", time = LocalTime(20, 0))
        val b = add("b", time = LocalTime(19, 0))
        add("a", time = LocalTime(18, 0))
        assertEquals(listOf(b.id), write { repository.listByDate(march20, null, 1, 1) }.map { it.id })
        assertEquals(listOf("b", "c"), write { repository.listByDate(march20, null, null, 1) }.map { it.guestName })
        assertEquals(listOf("a", "b"), write { repository.listByDate(march20, null, 2, 0) }.map { it.guestName })
    }

    @Test
    fun `search matches name and phone case-insensitively, newest date first, then time and id`() {
        val oldEvening = add("Anna Alt", date = march20, time = LocalTime(20, 0))
        val newLate = add("anna neu", date = LocalDate(2026, 3, 21), time = LocalTime(21, 0))
        val newEarly = add("ANNA Früh", date = LocalDate(2026, 3, 21), time = LocalTime(18, 0))
        val byPhone = add("Bert", date = march20, time = LocalTime(18, 0), guestPhone = "0170ANNA")
        add("Carl", date = LocalDate(2026, 3, 22), guestPhone = "0171")
        // Same date and time as newEarly with a lower id; see listByDate's ordering test.
        val moved = assertNotNull(write { repository.update(newLate.id, newLate.change(time = LocalTime(18, 0))) })
        val ids = write { repository.search("aNnA", null, 0) }.map { it.id }
        assertEquals(listOf(moved.id, newEarly.id, byPhone.id, oldEvening.id), ids)
        assertEquals(listOf(newEarly.id), write { repository.search("anna", 1, 1) }.map { it.id })
        assertTrue(write { repository.search("nobody", null, 0) }.isEmpty())
    }

    @Test
    fun `update writes the change whole and stamps updated_at`() {
        val reservation = add(guestPhone = "0170")
        val editor = write { EcrTestSeeds.employee(engine.driver, UUID.randomUUID()) }
        val customer = write { EcrTestSeeds.customer(engine.driver) }
        clock = LocalDateTime(2030, 1, 2, 8, 0, 0, 654_321_000)
        val change =
            ReservationChange(
                customerId = customer,
                guestName = "Renamed",
                guestPhone = null,
                partySize = 5,
                reservationDate = LocalDate(2026, 3, 23),
                reservationTime = LocalTime(12, 15),
                durationMinutes = 45,
                notes = "Allergy",
                status = ReservationStatus.SEATED,
                updatedBy = editor,
                tableGroups = 2,
                maxTablesPerGroup = 4,
                locationPreference = "1",
            )
        val updated = assertNotNull(write { repository.update(reservation.id, change) })
        assertEquals(
            reservation.copy(
                customerId = customer,
                guestName = "Renamed",
                guestPhone = null,
                partySize = 5,
                reservationDate = LocalDate(2026, 3, 23),
                reservationTime = LocalTime(12, 15),
                durationMinutes = 45,
                notes = "Allergy",
                status = ReservationStatus.SEATED,
                updatedBy = editor,
                updatedAt = clock,
                tableGroups = 2,
                maxTablesPerGroup = 4,
                locationPreference = "1",
            ),
            updated,
        )
        assertEquals(updated, write { repository.findById(reservation.id) })
    }

    @Test
    fun `update of an unknown id returns null`() {
        val reservation = add()
        assertNull(write { repository.update(9999, reservation.change()) })
    }

    @Test
    fun `delete reports whether a reservation was removed`() {
        val reservation = add()
        val other = add()
        assertTrue(write { repository.delete(reservation.id) })
        assertFalse(write { repository.delete(reservation.id) })
        assertNull(write { repository.findById(reservation.id) })
        assertNotNull(write { repository.findById(other.id) })
    }
}
