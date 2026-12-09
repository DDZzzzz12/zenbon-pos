package org.example.project.features.salesinvoice

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.example.project.features.salesinvoice.data.repository.ArNumberSequenceRepositoryImpl
import org.example.project.testutils.seed.TestDbScope
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import java.sql.Connection
import kotlin.test.assertEquals
import kotlin.test.assertFalse

/**
 * A year's first AR number is seeded under `AccountingLocks.AR_NUMBER_SEED` (advisory lock 4003), and only then.
 *
 * The increment finds no row for a year nobody has numbered yet, so two first issuances cannot meet on a row lock.
 * They meet on the seed lock instead: the second waits, increments again once the first committed (READ COMMITTED
 * sees the committed row) and never reaches the insert. Here a side connection holds lock 4003 while a first-of-year
 * issuance runs through the real repository on the TestDb engine: it must wait, and once the lock is released it must
 * complete with the year's first number. An issuance of a year that already has its row must not wait at all.
 *
 * A **Postgres** test on purpose: the advisory lock is a no-op on SQLite.
 *
 * RED without `writeLock.lock(AccountingLocks.AR_NUMBER_SEED)` in `ArNumberSequenceRepositoryImpl.nextNumber`: the
 * first-of-year issuance completes while the lock is held elsewhere.
 */
@Tag("testdb")
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class ArNumberSeedLockPostgresTest {
    private val seedLockId = 4003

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
    fun `a first-of-year issuance waits for the seed lock`() =
        runBlocking {
            val sideConn = holdSeedLock()
            val issued =
                try {
                    val issuance = async(Dispatchers.IO) { issue(year = 2041) }

                    delay(2_000)
                    assertFalse(
                        issuance.isCompleted,
                        "the first-of-year issuance completed while advisory lock $seedLockId was held elsewhere: " +
                            "ArNumberSequenceRepositoryImpl does not take AccountingLocks.AR_NUMBER_SEED before seeding the year's row",
                    )

                    sideConn.commit()
                    withTimeout(30_000) { issuance.await() }
                } finally {
                    if (!sideConn.isClosed) sideConn.close()
                }

            assertEquals("RG-2041-00001", issued)
            assertEquals("RG-2041-00002", issue(year = 2041), "the seeded row counts on")
        }

    @Test
    fun `an issuance of a year that has its row does not take the seed lock`() =
        runBlocking {
            assertEquals("RG-2042-00001", issue(year = 2042))

            val sideConn = holdSeedLock()
            try {
                val issued = withTimeout(10_000) { async(Dispatchers.IO) { issue(year = 2042) }.await() }
                assertEquals("RG-2042-00002", issued, "a running counter is incremented without the seed lock")
            } finally {
                sideConn.rollback()
                sideConn.close()
            }
        }

    /** One READ COMMITTED write transaction of the engine's transactor (its default), no retry. */
    private fun issue(year: Int): String = db.seed.write { repo.nextNumber(prefix = "RG", year = year) }

    /** A side connection holding `pg_advisory_xact_lock(4003)` until it commits or rolls back. */
    private fun holdSeedLock(): Connection {
        val sideConn = db.db.dataSource.connection
        sideConn.autoCommit = false
        sideConn
            .prepareStatement("SELECT pg_advisory_xact_lock($seedLockId)")
            .executeQuery()
            .use { it.next() }
        return sideConn
    }
}
