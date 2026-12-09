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
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlin.test.assertEquals

/**
 * The row lock is the only thing standing between two concurrent issuances and two invoices bearing
 * the same §14 UStG number. H2 in the default suite ran one connection, so it never contended and a
 * missing `forUpdate()` would pass unnoticed — this test is the one that would catch it. Runs on TestDb (embedded
 * Postgres, the fresh-install schema) since step 5 S4f; before, on `postgresTest` over an Exposed-created table.
 */
@Tag("testdb")
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
@DisplayName("Concurrent AR number issuance produces no duplicate and no gap")
class ArNumberSequenceConcurrencyTest {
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
    fun `fifty concurrent issuances yield fifty distinct consecutive numbers`() {
        val threads = 10
        val perThread = 5
        val pool = Executors.newFixedThreadPool(threads)

        val tasks =
            (1..threads).map {
                Callable {
                    (1..perThread).map {
                        db.seed.write { repo.nextNumber(prefix = "RG", year = 2027) }
                    }
                }
            }

        val issued =
            try {
                pool.invokeAll(tasks).flatMap { it.get(60, TimeUnit.SECONDS) }
            } finally {
                pool.shutdown()
            }

        assertEquals(threads * perThread, issued.size)
        assertEquals(issued.size, issued.toSet().size, "every number must be unique:\n${issued.sorted()}")
        assertEquals(
            (1..threads * perThread).map { "RG-2027-${it.toString().padStart(5, '0')}" },
            issued.sorted(),
            "the numbers must be consecutive from 1 — a gap is a §14 finding",
        )
    }
}
