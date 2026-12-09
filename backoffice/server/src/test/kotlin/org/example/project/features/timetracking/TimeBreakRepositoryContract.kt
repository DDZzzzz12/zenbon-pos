package org.example.project.features.timetracking

import kotlinx.coroutines.runBlocking
import kotlinx.datetime.LocalDate
import kotlinx.datetime.LocalDateTime
import org.example.project.db.DatabaseEngine
import org.example.project.features.timetracking.data.repository.TimeBreakRepositoryImpl
import org.example.project.features.timetracking.data.repository.TimeEntryRepositoryImpl
import org.example.project.features.timetracking.domain.repository.TimeBreakRepository
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import java.util.UUID
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Behaviour [TimeBreakRepositoryImpl] must show on every engine (see [TimeEntryRepositoryContract]). */
abstract class TimeBreakRepositoryContract {
    abstract fun newEngine(): DatabaseEngine

    protected open fun afterEngineClosed() = Unit

    protected lateinit var engine: DatabaseEngine
    protected lateinit var repository: TimeBreakRepository
    private lateinit var employee: UUID

    @BeforeEach
    fun setUpContract() {
        engine = newEngine()
        repository = TimeBreakRepositoryImpl(engine)
        employee = write { TimeTrackingStubRows.employee(engine) }
    }

    @AfterEach
    fun closeEngine() {
        engine.close()
        afterEngineClosed()
    }

    protected fun <T> write(block: () -> T): T = runBlocking { engine.transactor.run(write = true, block = block) }

    private fun entry(): UUID =
        write {
            TimeEntryRepositoryImpl(engine)
                .create(employee, LocalDate(2026, 3, 1), LocalDateTime(2026, 3, 1, 8, 0), false, null, null)
                .id
        }

    private fun at(
        hour: Int,
        minute: Int = 0,
    ) = LocalDateTime(2026, 3, 1, hour, minute)

    @Test
    fun `findByEntryIds groups the breaks of entries with none, one and two`() {
        val none = entry()
        val one = entry()
        val two = entry()
        val single = write { repository.create(one, at(10), at(10, 15)) }
        val late = write { repository.create(two, at(14), at(14, 30)) }
        val early = write { repository.create(two, at(9)) }

        val found = write { repository.findByEntryIds(listOf(none, one, two)) }

        assertEquals(setOf(one, two), found.keys)
        assertEquals(listOf(single), found[one])
        assertEquals(listOf(early, late), found[two])
        assertEquals(at(10, 15), found.getValue(one).single().breakEnd)
        assertNull(found.getValue(two).first().breakEnd)
    }

    @Test
    fun `findByEntryIds is empty for empty input and chunks a long id list`() {
        assertTrue(write { repository.findByEntryIds(emptyList()) }.isEmpty())

        val entry = entry()
        val created = write { repository.create(entry, at(10)) }
        val ids = List(1_200) { UUID.randomUUID() } + entry

        assertEquals(mapOf(entry to listOf(created)), write { repository.findByEntryIds(ids) })
    }

    @Test
    fun `findOpen returns the open break, the latest started of several`() {
        val entry = entry()
        assertNull(write { repository.findOpen(entry) })

        write { repository.create(entry, at(8), at(8, 10)) }
        assertNull(write { repository.findOpen(entry) })

        write { repository.create(entry, at(9)) }
        val latest = write { repository.create(entry, at(11)) }
        assertEquals(latest, write { repository.findOpen(entry) })
    }

    @Test
    fun `end closes the break, an unknown id is false`() {
        val entry = entry()
        val open = write { repository.create(entry, at(12)) }

        assertTrue(write { repository.end(open.id, at(12, 20)) })
        assertNull(write { repository.findOpen(entry) })
        assertEquals(at(12, 20), assertNotNull(write { repository.findByEntryIds(listOf(entry)) }[entry]).single().breakEnd)
        assertFalse(write { repository.end(UUID.randomUUID(), at(13)) })
    }
}
