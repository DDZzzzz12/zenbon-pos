package org.example.project.features.salesinvoice

import app.cash.sqldelight.db.QueryResult
import kotlinx.coroutines.runBlocking
import org.example.project.db.DatabaseEngine
import org.example.project.features.salesinvoice.data.repository.ArNumberSequenceRepositoryImpl
import org.example.project.features.salesinvoice.domain.repository.ArNumberSequenceRepository
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

/**
 * Behaviour [ArNumberSequenceRepositoryImpl] must show on every engine: a gapless §14 UStG sequence per prefix and
 * year, `startAt` seeding only a new counter, padding as a floor, and a rolled-back issuance returning its number.
 * Subclasses supply a fresh, empty database with the accounting schema per test through [newEngine]. Every call runs
 * inside the engine's own write transaction, as the issuing service runs it.
 */
abstract class ArNumberSequenceRepositoryContract {
    abstract fun newEngine(): DatabaseEngine

    /** Cleanup that must run once the engine is closed (deleting a database file). */
    protected open fun afterEngineClosed() = Unit

    protected lateinit var engine: DatabaseEngine
    private lateinit var repository: ArNumberSequenceRepository

    @BeforeEach
    fun setUpContract() {
        engine = newEngine()
        repository = ArNumberSequenceRepositoryImpl(engine)
    }

    @AfterEach
    fun closeEngine() {
        engine.close()
        afterEngineClosed()
    }

    private fun <T> write(block: () -> T): T = runBlocking { engine.transactor.run(write = true, block = block) }

    private fun next(
        year: Int = 2027,
        startAt: Long = 1L,
        padding: Int = 5,
        prefix: String = "RG",
    ): String = write { repository.nextNumber(prefix = prefix, year = year, startAt = startAt, padding = padding) }

    @Test
    fun `the first number of a year is one, zero-padded`() {
        assertEquals("RG-2027-00001", next())
    }

    @Test
    fun `numbers increment without gaps, across transactions and within one`() {
        val separate = (1..3).map { next() }
        val together = write { (1..2).map { repository.nextNumber(prefix = "RG", year = 2027) } }

        assertEquals(listOf("RG-2027-00001", "RG-2027-00002", "RG-2027-00003"), separate)
        assertEquals(listOf("RG-2027-00004", "RG-2027-00005"), together)
    }

    @Test
    fun `each prefix and year has its own counter`() {
        next(year = 2027)
        next(year = 2027)

        assertEquals("RG-2028-00001", next(year = 2028))
        assertEquals("GS-2027-00001", next(prefix = "GS"))
        assertEquals("RG-2027-00003", next(year = 2027))
        assertEquals(3L, write { countRows() }, "one row per (prefix, year)")
    }

    @Test
    fun `a start value seeds a new counter and never resets a running one`() {
        assertEquals("RG-2027-00144", next(startAt = 144L))
        assertEquals("RG-2027-00145", next(startAt = 999L), "startAt is ignored once the counter runs")
        assertEquals("RG-2027-00146", next(startAt = 1L), "startAt can never move a counter back")
    }

    @Test
    fun `padding is a floor, not a truncation`() {
        assertEquals("RG-2027-100000", next(startAt = 100_000L), "a number wider than the padding is printed in full")
        assertEquals("RG-2027-100001", next(padding = 3))
        assertEquals("RG-2028-0007", next(year = 2028, startAt = 7L, padding = 4))
    }

    @Test
    fun `a rolled-back issuance returns its number`() {
        assertEquals("RG-2027-00001", next())

        assertFailsWith<IllegalStateException> {
            write {
                repository.nextNumber(prefix = "RG", year = 2027)
                error("invoice write failed after the number was drawn")
            }
        }

        assertEquals("RG-2027-00002", next(), "the failed issuance's number is issued again")
    }

    @Test
    fun `a rolled-back first issuance of a year leaves no counter row behind`() {
        assertFailsWith<IllegalStateException> {
            write {
                repository.nextNumber(prefix = "RG", year = 2029, startAt = 50L)
                error("invoice write failed after the year's first number was drawn")
            }
        }

        assertEquals(0L, write { countRows() }, "the seed rolls back with the issuance")
        assertEquals("RG-2029-00050", next(year = 2029, startAt = 50L), "the year's first number is issued again")
    }

    @Test
    fun `a blank prefix and a start below one are refused before anything is written`() {
        assertFailsWith<IllegalArgumentException> { next(prefix = " ") }
        assertFailsWith<IllegalArgumentException> { next(startAt = 0L) }
        assertEquals(0L, write { countRows() })
    }

    private fun countRows(): Long =
        engine.driver
            .executeQuery(
                null,
                "SELECT COUNT(*) FROM ar_number_sequence",
                { cursor ->
                    cursor.next()
                    QueryResult.Value(cursor.getLong(0) ?: 0L)
                },
                0,
            ).value
}
