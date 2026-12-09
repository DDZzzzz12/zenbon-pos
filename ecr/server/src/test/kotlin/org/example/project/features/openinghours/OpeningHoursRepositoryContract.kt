package org.example.project.features.openinghours

import kotlinx.coroutines.runBlocking
import kotlinx.datetime.LocalDate
import kotlinx.datetime.LocalDateTime
import kotlinx.datetime.LocalTime
import org.example.project.db.DatabaseEngine
import org.example.project.db.DbErrorKind
import org.example.project.db.EcrTestSeeds
import org.example.project.features.openinghours.data.repository.OpeningHoursRepositoryImpl
import org.example.project.features.openinghours.domain.models.NewOpeningHoursOverride
import org.example.project.features.openinghours.domain.models.NewOpeningHoursSlot
import org.example.project.features.openinghours.domain.models.OpeningHoursOverrideChange
import org.example.project.features.openinghours.domain.models.OpeningHoursOverrideRecord
import org.example.project.features.openinghours.domain.models.OpeningHoursRecord
import org.example.project.features.openinghours.domain.repository.OpeningHoursRepository
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Behaviour [OpeningHoursRepositoryImpl] must show on every engine; each call runs in the engine's write transaction. */
abstract class OpeningHoursRepositoryContract {
    abstract fun newEngine(): DatabaseEngine

    /** Cleanup that must run once the engine is closed (deleting a database file). */
    protected open fun afterEngineClosed() = Unit

    protected lateinit var engine: DatabaseEngine
    private lateinit var repository: OpeningHoursRepository

    private val clock = LocalDateTime(2030, 1, 1, 10, 0, 0, 0)

    @BeforeEach
    fun setUpContract() {
        engine = newEngine()
        write {
            EcrTestSeeds.shop(engine.driver, 1)
            EcrTestSeeds.shop(engine.driver, 2)
        }
        repository = OpeningHoursRepositoryImpl(engine) { clock }
    }

    @AfterEach
    fun closeEngine() {
        engine.close()
        afterEngineClosed()
    }

    private fun <T> write(block: () -> T): T = runBlocking { engine.transactor.run(write = true, block = block) }

    private fun slot(
        day: Int,
        open: LocalTime,
        close: LocalTime,
        closed: Boolean = false,
        shop: Long = 1,
    ): OpeningHoursRecord = write { repository.createSlot(NewOpeningHoursSlot(day, open, close, closed, shop)) }

    private fun override(
        date: LocalDate,
        open: LocalTime? = null,
        close: LocalTime? = null,
        closed: Boolean = true,
        reason: String? = null,
        shop: Long = 1,
    ): OpeningHoursOverrideRecord = write { repository.createOverride(NewOpeningHoursOverride(date, open, close, closed, reason, shop)) }

    @Test
    fun `a slot round-trips with whole minutes and with seconds`() {
        val plain = slot(0, LocalTime(8, 0), LocalTime(12, 0))
        val seconds = slot(1, LocalTime(8, 0, 30), LocalTime(12, 15, 45))

        assertEquals(LocalTime(8, 0), plain.openTime)
        assertEquals(LocalTime(12, 0), plain.closeTime)
        assertEquals(0, plain.dayOfWeek)
        assertFalse(plain.isClosed)
        assertEquals(1, plain.shopId)
        assertEquals(clock, plain.createdAt)
        assertEquals(LocalTime(8, 0, 30), seconds.openTime)
        assertEquals(LocalTime(12, 15, 45), seconds.closeTime)
        assertEquals(listOf(plain), write { repository.getByDayOfWeek(0, 1) })
        assertEquals(listOf(seconds), write { repository.getByDayOfWeek(1, 1) })
    }

    @Test
    fun `getAll orders by day and keeps insertion order within a day`() {
        val laterDay = slot(2, LocalTime(9, 0), LocalTime(10, 0))
        val noon = slot(0, LocalTime(12, 0), LocalTime(14, 0))
        val morning = slot(0, LocalTime(8, 0), LocalTime(11, 0))

        assertEquals(listOf(noon.id, morning.id, laterDay.id), write { repository.getAll(1) }.map { it.id })
    }

    @Test
    fun `getByDayOfWeek returns that day's slots in insertion order`() {
        val noon = slot(3, LocalTime(12, 0), LocalTime(14, 0))
        slot(4, LocalTime(9, 0), LocalTime(10, 0))
        val morning = slot(3, LocalTime(8, 0), LocalTime(11, 0))

        assertEquals(listOf(noon.id, morning.id), write { repository.getByDayOfWeek(3, 1) }.map { it.id })
        assertTrue(write { repository.getByDayOfWeek(5, 1) }.isEmpty())
    }

    @Test
    fun `reads are scoped to the shop`() {
        val mine = slot(0, LocalTime(8, 0), LocalTime(9, 0), shop = 1)
        val theirs = slot(0, LocalTime(10, 0), LocalTime(11, 0), shop = 2)

        assertEquals(listOf(mine.id), write { repository.getAll(1) }.map { it.id })
        assertEquals(listOf(theirs.id), write { repository.getByDayOfWeek(0, 2) }.map { it.id })
    }

    @Test
    fun `deleteAll leaves another shop's rows`() {
        slot(0, LocalTime(8, 0), LocalTime(9, 0), shop = 1)
        val kept = slot(0, LocalTime(10, 0), LocalTime(11, 0), shop = 2)

        write { repository.deleteAll(1) }

        assertTrue(write { repository.getAll(1) }.isEmpty())
        assertEquals(listOf(kept.id), write { repository.getAll(2) }.map { it.id })
    }

    @Test
    fun `an override is found by id and by date, with its times and reason`() {
        val created =
            override(LocalDate(2030, 12, 24), LocalTime(10, 0), LocalTime(14, 30, 15), closed = false, reason = "Heiligabend")

        assertEquals(LocalDate(2030, 12, 24), created.overrideDate)
        assertEquals(LocalTime(10, 0), created.openTime)
        assertEquals(LocalTime(14, 30, 15), created.closeTime)
        assertFalse(created.isClosed)
        assertEquals("Heiligabend", created.reason)
        assertEquals(1, created.shopId)
        assertEquals(clock, created.createdAt)
        assertEquals(created, write { repository.getOverrideById(created.id) })
        assertEquals(created, write { repository.getOverrideByDate(LocalDate(2030, 12, 24), 1) })
        assertNull(write { repository.getOverrideById(9_999) })
        assertNull(write { repository.getOverrideByDate(LocalDate(2030, 12, 25), 1) })
        assertNull(write { repository.getOverrideByDate(LocalDate(2030, 12, 24), 2) })
    }

    @Test
    fun `an override without times or reason round-trips nulls`() {
        val created = override(LocalDate(2030, 12, 25))

        assertNull(created.openTime)
        assertNull(created.closeTime)
        assertNull(created.reason)
        assertTrue(created.isClosed)
        assertEquals(created, write { repository.getOverrideById(created.id) })
    }

    @Test
    fun `the same date in another shop is allowed`() {
        override(LocalDate(2030, 12, 25), shop = 1)
        val other = override(LocalDate(2030, 12, 25), shop = 2)

        assertEquals(2, other.shopId)
    }

    @Test
    fun `the same date in the same shop is a unique violation`() {
        override(LocalDate(2030, 12, 25))

        val failure = assertFailsWith<Throwable> { override(LocalDate(2030, 12, 25)) }

        assertEquals(DbErrorKind.UNIQUE_VIOLATION, engine.errors.kindOf(failure))
    }

    @Test
    fun `a range is inclusive at both ends, ordered by date and scoped to the shop`() {
        val last = override(LocalDate(2030, 3, 10))
        val first = override(LocalDate(2030, 3, 1))
        val middle = override(LocalDate(2030, 3, 5))
        override(LocalDate(2030, 2, 28))
        override(LocalDate(2030, 3, 11))
        override(LocalDate(2030, 3, 5), shop = 2)

        val found = write { repository.getOverridesByDateRange(LocalDate(2030, 3, 1), LocalDate(2030, 3, 10), 1) }

        assertEquals(listOf(first.id, middle.id, last.id), found.map { it.id })
    }

    @Test
    fun `updateOverride writes the whole change and keeps date, shop and creation time`() {
        val created = override(LocalDate(2030, 6, 1), LocalTime(9, 0), LocalTime(12, 0), closed = false, reason = "Alt")

        val updated =
            assertNotNull(
                write {
                    repository.updateOverride(created.id, OpeningHoursOverrideChange(LocalTime(10, 0), null, true, "Neu"))
                },
            )

        assertEquals(created.copy(openTime = LocalTime(10, 0), closeTime = null, isClosed = true, reason = "Neu"), updated)
        assertEquals(updated, write { repository.getOverrideById(created.id) })
    }

    @Test
    fun `updateOverride of an unknown id is null`() {
        assertNull(write { repository.updateOverride(9_999, OpeningHoursOverrideChange(null, null, true, null)) })
    }

    @Test
    fun `deleteOverride is true for a known id and false for an unknown one`() {
        val created = override(LocalDate(2030, 6, 1))

        assertTrue(write { repository.deleteOverride(created.id) })
        assertNull(write { repository.getOverrideById(created.id) })
        assertFalse(write { repository.deleteOverride(created.id) })
    }
}
