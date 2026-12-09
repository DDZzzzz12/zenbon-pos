package org.example.project.service

import kotlinx.coroutines.DelicateCoroutinesApi
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.GlobalScope
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.runBlocking
import org.example.project.core.config.ShopConfigurationManager
import org.example.project.db.Isolation
import org.example.project.features.order.domain.service.RotationAssignmentService
import org.example.project.testutils.seed.TestDbScope
import org.example.project.testutils.seed.services.poolEmployee
import org.example.project.testutils.seed.services.rotationAssignmentService
import org.example.project.testutils.seed.testDbApp
import org.example.project.utils.errorHandling.RetryConfig
import org.example.project.utils.errorHandling.withRetryThrows
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test

/**
 * The rotation pick under concurrency, on TestDb (real Postgres, step 5 S4l): each pick runs as the order open runs
 * it, `pickInTransaction` in a REPEATABLE_READ write transaction under `withRetryThrows`.
 */
@Tag("testdb")
class RotationAssignmentConcurrencyTest {
    private lateinit var db: TestDbScope
    private lateinit var service: RotationAssignmentService

    /** Binds this test's database and builds the rotation pick on it. */
    private fun on(scope: TestDbScope) {
        db = scope
        service = scope.rotationAssignmentService()
    }

    @Test
    fun `parallel picks over a full pool assign distinct employees`() {
        testDbApp(
            setupData = {
                on(it)
                db.seed.shop()
                val poolSize = 8
                (1..poolSize).forEach { db.poolEmployee("%03d".format(it)) }

                runBlocking {
                    ShopConfigurationManager.setOrderRotationCursor(null)
                    ShopConfigurationManager.refreshConfiguration()

                    // poolSize parallel picks, each on its caller's transaction as the order open runs it:
                    // REPEATABLE_READ under withRetryThrows. Without serialization, concurrent reads of the
                    // cursor hand the same employee to multiple callers (duplicates). On PostgreSQL the cursor
                    // lock (1003, held to commit) serialises them, and a waiter whose snapshot predates the
                    // winner's commit fails (40001) and is retried on a fresh one. Each pick advances the
                    // cursor exactly once -> all distinct. (TestDb's pool holds 4 connections, so at most four
                    // picks are in flight at once; the other four queue for a connection.)
                    val picked =
                        coroutineScope {
                            (1..poolSize)
                                .map {
                                    async {
                                        withRetryThrows(operationName = "parallelPick", config = RetryConfig.AGGRESSIVE) {
                                            db.engine.transactor.run(write = true, isolation = Isolation.REPEATABLE_READ) {
                                                service.pickInTransaction().employeeNumber
                                            }
                                        }
                                    }
                                }.awaitAll()
                        }

                    val distinct = picked.toSet()
                    assertEquals(poolSize, distinct.size)
                }
            },
        ) { _, _ -> }
    }

    /**
     * emu20 NOTE-r: two station opens in the same second both went to the same waiter. The pick
     * wrote its (still uncommitted) cursor into the shared configuration cache, and an unrelated
     * request — a takeaway in the QA burst — reloaded that cache in its own transaction, which could
     * not see the uncommitted write and so put the OLD cursor back. The next pick then handed out the
     * same employee. Reproduced here deterministically: the stale reload runs in a separate
     * transaction while the first pick's transaction is still open.
     */
    @Test
    fun `a cache reload from another transaction during a pick cannot hand out the same employee twice`() {
        testDbApp(
            setupData = {
                on(it)
                db.seed.shop()
                (1..3).forEach { db.poolEmployee("%03d".format(it)) }
            },
        ) { _, _ ->
            runBlocking {
                ShopConfigurationManager.setOrderRotationCursor(null)

                val first =
                    db.engine.transactor.run(write = true) {
                        // The table open's pick: on the caller's transaction, cursor lock held to its commit.
                        val picked = service.pickInTransaction()
                        // Another request's transaction reloads the shared config while this pick is
                        // uncommitted (its own transactor run, on another thread and connection).
                        runBlocking {
                            @OptIn(DelicateCoroutinesApi::class)
                            GlobalScope.async(Dispatchers.IO) { ShopConfigurationManager.refreshConfiguration() }.await()
                        }
                        picked
                    }

                val second = service.pickNextEmployee()
                assertNotEquals(first.employeeNumber, second.employeeNumber, "the second open went to the same waiter")
            }
        }
    }
}
