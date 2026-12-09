package org.example.project.features.salesinvoice

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.runBlocking
import org.example.project.db.DatabaseEngine
import org.example.project.features.salesinvoice.data.repository.ArNumberSequenceRepositoryImpl
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals

/**
 * Concurrent AR number issuance on every engine: fifty coroutines, each drawing one number in its own write
 * transaction on a year nobody has numbered yet, get fifty distinct consecutive numbers — no duplicate (two invoices
 * with one §14 number) and no gap.
 *
 * On PostgreSQL the transactions overlap: the first issuances find no row and meet on `AccountingLocks.AR_NUMBER_SEED`,
 * the later ones serialise on the counter row their increment locks. SQLite serialises its writers (`BEGIN
 * IMMEDIATE`), so there the case shows the serialised result.
 */
abstract class ArNumberSequenceConcurrencyContract {
    abstract fun newEngine(): DatabaseEngine

    /** Cleanup that must run once the engine is closed (deleting a database file). */
    protected open fun afterEngineClosed() = Unit

    protected lateinit var engine: DatabaseEngine
    private lateinit var repository: ArNumberSequenceRepositoryImpl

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

    @Test
    fun `fifty concurrent issuances on a fresh year yield fifty distinct consecutive numbers`() {
        val issuers = 50

        val issued =
            runBlocking(Dispatchers.IO) {
                (1..issuers)
                    .map {
                        async {
                            engine.transactor.run(write = true) { repository.nextNumber(prefix = "RG", year = 2031) }
                        }
                    }.awaitAll()
            }

        assertEquals(issuers, issued.toSet().size, "every number must be unique:\n${issued.sorted()}")
        assertEquals(
            (1..issuers).map { "RG-2031-${it.toString().padStart(5, '0')}" },
            issued.sorted(),
            "the numbers must be consecutive from 1 — a gap is a §14 finding",
        )
    }
}
