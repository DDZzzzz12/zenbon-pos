package org.example.project.features.reservation

import kotlinx.coroutines.runBlocking
import kotlinx.datetime.LocalDate
import kotlinx.datetime.LocalDateTime
import kotlinx.datetime.LocalTime
import org.example.project.core.domain.enums.reservation.ReservationRuleType
import org.example.project.db.DatabaseEngine
import org.example.project.db.DbErrorKind
import org.example.project.features.reservation.data.repository.ReservationRuleRepositoryImpl
import org.example.project.features.reservation.domain.models.NewReservationRule
import org.example.project.features.reservation.domain.models.ReservationRuleChange
import org.example.project.features.reservation.domain.models.ReservationRuleRecord
import org.example.project.features.reservation.domain.repository.ReservationRuleRepository
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Behaviour [ReservationRuleRepositoryImpl] must show on every engine; each call runs in the engine's write transaction. */
abstract class ReservationRuleRepositoryContract {
    abstract fun newEngine(): DatabaseEngine

    /** Cleanup that must run once the engine is closed (deleting a database file). */
    protected open fun afterEngineClosed() = Unit

    private lateinit var engine: DatabaseEngine
    private lateinit var repository: ReservationRuleRepository

    private val clock = LocalDateTime(2030, 1, 1, 10, 30, 0, 123_456_000)

    @BeforeEach
    fun setUpContract() {
        engine = newEngine()
        repository = ReservationRuleRepositoryImpl(engine) { clock }
    }

    @AfterEach
    fun closeEngine() {
        engine.close()
        afterEngineClosed()
    }

    private fun <T> write(block: () -> T): T = runBlocking { engine.transactor.run(write = true, block = block) }

    private fun day(day: Int) = LocalDate(2030, 6, day)

    private fun add(
        date: LocalDate,
        type: ReservationRuleType = ReservationRuleType.FIXED_DURATION,
    ): ReservationRuleRecord = write { repository.create(NewReservationRule(date, type, 90, null, LocalTime(18, 0), LocalTime(22, 0))) }

    @Test
    fun `create round-trips every field including times and the slot json`() {
        val slots = """["18:00","19:30"]"""
        val created =
            write {
                repository.create(
                    NewReservationRule(day(15), ReservationRuleType.TIME_SLOTS, 120, slots, LocalTime(18, 30), LocalTime(22, 30, 15)),
                )
            }
        val found = assertNotNull(write { repository.findById(created.id) })
        assertEquals(created, found)
        assertEquals(day(15), found.ruleDate)
        assertEquals(ReservationRuleType.TIME_SLOTS, found.ruleType)
        assertEquals(120, found.durationMinutes)
        assertEquals(slots, found.timeSlots)
        assertEquals(LocalTime(18, 30), found.startTime)
        assertEquals(LocalTime(22, 30, 15), found.endTime)
        assertEquals(clock, found.createdAt)
    }

    @Test
    fun `create keeps null optional fields null`() {
        val created = write { repository.create(NewReservationRule(day(16), ReservationRuleType.FIXED_DURATION, null, null, null, null)) }
        val found = assertNotNull(write { repository.findById(created.id) })
        assertNull(found.durationMinutes)
        assertNull(found.timeSlots)
        assertNull(found.startTime)
        assertNull(found.endTime)
    }

    @Test
    fun `a second rule for the same date violates the unique index`() {
        add(day(15))
        val failure = assertFailsWith<Throwable> { add(day(15)) }
        assertEquals(DbErrorKind.UNIQUE_VIOLATION, engine.errors.kindOf(failure))
    }

    @Test
    fun `findByDate returns the rule of that date only`() {
        val rule = add(day(15))
        add(day(16))
        assertEquals(rule, write { repository.findByDate(day(15)) })
        assertNull(write { repository.findByDate(day(17)) })
    }

    @Test
    fun `listByDateRange is inclusive at both ends and ordered by date`() {
        // inserted out of date order, so the order assertion can fail
        add(day(20))
        add(day(10))
        add(day(15))
        add(day(5))
        add(day(25))
        val dates = write { repository.listByDateRange(day(10), day(20)) }.map { it.ruleDate }
        assertEquals(listOf(day(10), day(15), day(20)), dates)
        assertEquals(listOf(day(15)), write { repository.listByDateRange(day(15), day(15)) }.map { it.ruleDate })
        assertTrue(write { repository.listByDateRange(day(26), day(30)) }.isEmpty())
    }

    @Test
    fun `update writes the change whole and keeps created_at and the date`() {
        val rule = add(day(15))
        val updated =
            assertNotNull(
                write {
                    repository.update(
                        rule.id,
                        ReservationRuleChange(ReservationRuleType.TIME_SLOTS, null, """["19:00"]""", LocalTime(19, 0, 30), null),
                    )
                },
            )
        assertEquals(rule.id, updated.id)
        assertEquals(day(15), updated.ruleDate)
        assertEquals(ReservationRuleType.TIME_SLOTS, updated.ruleType)
        assertNull(updated.durationMinutes)
        assertEquals("""["19:00"]""", updated.timeSlots)
        assertEquals(LocalTime(19, 0, 30), updated.startTime)
        assertNull(updated.endTime)
        assertEquals(rule.createdAt, updated.createdAt)
        assertEquals(updated, write { repository.findById(rule.id) })
    }

    @Test
    fun `update of an unknown id returns null`() {
        assertNull(write { repository.update(9999, ReservationRuleChange(ReservationRuleType.FIXED_DURATION, null, null, null, null)) })
    }

    @Test
    fun `delete reports whether a rule was removed`() {
        val rule = add(day(15))
        val other = add(day(16))
        assertTrue(write { repository.delete(rule.id) })
        assertFalse(write { repository.delete(rule.id) })
        assertNull(write { repository.findById(rule.id) })
        assertNotNull(write { repository.findById(other.id) })
    }
}
