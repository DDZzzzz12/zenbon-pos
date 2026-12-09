package org.example.project.features.salesinvoice

import org.example.project.features.salesinvoice.data.repository.ArNumberSequenceRepositoryImpl
import org.example.project.testutils.seed.SqliteDbScope
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import java.util.concurrent.Callable
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlin.test.assertEquals

/** The SQLite counterpart of [ArNumberSequenceConcurrencyTest]: a gap or a duplicate here is a §14 UStG finding too. */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
@DisplayName("Concurrent AR number issuance produces no duplicate and no gap on SQLite")
class ArNumberSequenceConcurrencySqliteTest {
    private lateinit var db: SqliteDbScope
    private lateinit var repo: ArNumberSequenceRepositoryImpl

    @BeforeAll
    fun setUp() {
        db = SqliteDbScope.open()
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

        val issued =
            try {
                pool
                    .invokeAll(
                        (1..threads).map {
                            Callable { (1..perThread).map { db.seed.write { repo.nextNumber(prefix = "RG", year = 2027) } } }
                        },
                    ).flatMap { it.get(60, TimeUnit.SECONDS) }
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
