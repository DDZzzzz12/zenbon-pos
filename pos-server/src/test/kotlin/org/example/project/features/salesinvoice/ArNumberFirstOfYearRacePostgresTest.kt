package org.example.project.features.salesinvoice

import org.example.project.features.salesinvoice.data.repository.ArNumberSequenceRepositoryImpl
import org.example.project.testutils.seed.TestDbScope
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import java.util.concurrent.Callable
import java.util.concurrent.CyclicBarrier
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlin.test.assertEquals

/**
 * Two sales invoices that are the first of their year at the same moment both used to find no
 * `ar_number_sequence` row to lock, both INSERT one, and the loser died on
 * `ar_number_sequence_prefix_year_unique` — a 500 on issuance. Mirrors
 * `BillNumberConcurrencyPostgresTest` for the bill counter.
 *
 * Each year below starts with no row and is hit by several writers released together from a
 * barrier, each in one READ COMMITTED write transaction of the TestDb engine's transactor, which never retries — a
 * retry would otherwise paper over the duplicate-key failure and let the old code pass. Postgres only: H2 ran one
 * connection and never contended. (Until step 5 S4f on `postgresTest` with Exposed's `maxAttempts = 1`; the TestDb
 * pool holds four connections, so two of the six writers queue for one, as they would on a busy pool.)
 */
@Tag("testdb")
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
@DisplayName("Concurrent first-of-year AR numbers: no duplicate key, no duplicate, no gap")
class ArNumberFirstOfYearRacePostgresTest {
    private lateinit var db: TestDbScope
    private lateinit var repo: ArNumberSequenceRepositoryImpl

    @BeforeAll
    fun setUp() {
        db = TestDbScope.open(bootDefaults = false)
        repo = ArNumberSequenceRepositoryImpl(db.engine)
    }

    @AfterAll
    fun tearDown() {
        if (::db.isInitialized) db.close()
    }

    @Test
    fun `writers racing for a year's first number all succeed with consecutive numbers`() {
        val writers = 6
        val years = 2030..2039
        val pool = Executors.newFixedThreadPool(writers)

        try {
            for (year in years) {
                val barrier = CyclicBarrier(writers)
                val tasks =
                    (1..writers).map {
                        Callable {
                            barrier.await(30, TimeUnit.SECONDS)
                            db.seed.write {
                                val number = repo.nextNumber(prefix = "RG", year = year)
                                Thread.sleep(20) // hold the counter while the others queue on it
                                number
                            }
                        }
                    }
                val issued = pool.invokeAll(tasks).map { it.get(60, TimeUnit.SECONDS) }

                assertEquals(
                    (1..writers).map { "RG-$year-${it.toString().padStart(5, '0')}" },
                    issued.sorted(),
                    "year $year: every racing writer gets a distinct number, consecutive from 1",
                )
            }
        } finally {
            pool.shutdown()
        }
    }
}
