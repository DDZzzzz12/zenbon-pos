package org.example.project.features.openinghours

import kotlinx.coroutines.runBlocking
import kotlinx.datetime.LocalDate
import kotlinx.datetime.LocalTime
import org.example.project.features.openinghours.data.service.OpeningHoursServiceImpl
import org.example.project.features.openinghours.domain.service.OpeningHoursService
import org.example.project.testutils.seed.TestDbScope
import org.example.project.testutils.seed.platform.openingHours
import org.example.project.testutils.seed.platform.openingHoursOverride
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** What the reservation module relies on: an override beats the weekly plan, and slots keep insertion order. On TestDb. */
@Tag("testdb")
class OpeningHoursResolutionTest {
    private lateinit var db: TestDbScope
    private lateinit var service: OpeningHoursService

    // 2030-01-07 is a Monday: day 0 in `DayOfWeek.ordinal`.
    private val monday = LocalDate(2030, 1, 7)

    @BeforeEach
    fun setup() {
        db = TestDbScope.open()
        db.seed.shop()
        service = OpeningHoursServiceImpl(repository = db.seed.repository(), shops = db.seed.repository(), tx = db.engine.transactor)
    }

    @AfterEach
    fun teardown() {
        db.close()
    }

    /** Like the reservation module: inside the caller's transaction. */
    private fun resolve(date: LocalDate): OpeningHoursService.ResolvedHours? = runBlocking { db.engine.transactor.run { service.resolveForDate(date) } }

    @Test
    fun `no slots and no override resolves to null`() {
        assertNull(resolve(monday))
    }

    @Test
    fun `two open slots on a weekday come back in insertion order`() {
        db.seed.openingHours(0, LocalTime(17, 0), LocalTime(22, 0))
        db.seed.openingHours(0, LocalTime(11, 0), LocalTime(14, 0))

        val hours = assertNotNullHours(resolve(monday))

        assertTrue(hours.isOpen)
        assertEquals(
            listOf(
                OpeningHoursService.ResolvedHours.TimeSlot(LocalTime(17, 0), LocalTime(22, 0)),
                OpeningHoursService.ResolvedHours.TimeSlot(LocalTime(11, 0), LocalTime(14, 0)),
            ),
            hours.slots,
        )
    }

    @Test
    fun `a day with only closed slots is closed`() {
        db.seed.openingHours(0, isClosed = true)

        val hours = assertNotNullHours(resolve(monday))

        assertFalse(hours.isOpen)
        assertTrue(hours.slots.isEmpty())
    }

    @Test
    fun `a closed override wins over the weekly plan and carries its reason`() {
        db.seed.openingHours(0, LocalTime(11, 0), LocalTime(14, 0))
        db.seed.openingHoursOverride(monday, isClosed = true, reason = "Betriebsferien")

        val hours = assertNotNullHours(resolve(monday))

        assertFalse(hours.isOpen)
        assertEquals("Betriebsferien", hours.reason)
    }

    @Test
    fun `an override with times yields exactly one slot`() {
        db.seed.openingHours(0, LocalTime(11, 0), LocalTime(14, 0))
        db.seed.openingHoursOverride(monday, LocalTime(12, 0), LocalTime(16, 30), isClosed = false)

        val hours = assertNotNullHours(resolve(monday))

        assertTrue(hours.isOpen)
        assertEquals(listOf(OpeningHoursService.ResolvedHours.TimeSlot(LocalTime(12, 0), LocalTime(16, 30))), hours.slots)
    }

    @Test
    fun `resolveForDate reads on the caller's transaction`() {
        db.seed.openingHours(0, LocalTime(11, 0), LocalTime(14, 0))

        val hours = runBlocking { db.engine.transactor.run { service.resolveForDate(monday) } }

        assertEquals(listOf(OpeningHoursService.ResolvedHours.TimeSlot(LocalTime(11, 0), LocalTime(14, 0))), assertNotNullHours(hours).slots)
    }

    private fun assertNotNullHours(hours: OpeningHoursService.ResolvedHours?): OpeningHoursService.ResolvedHours =
        checkNotNull(hours) { "expected resolved hours" }
}
