package org.example.project.service

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.DelicateCoroutinesApi
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.GlobalScope
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.example.project.core.config.ShopConfigurationManager
import org.example.project.db.Isolation
import org.example.project.features.order.data.service.RotationAssignmentServiceImpl
import org.example.project.features.setup.domain.repository.ShopInfoRepository
import org.example.project.infrastructure.di.reposModuleOn
import org.example.project.infrastructure.di.serializationModule
import org.example.project.testutils.seed.TestDbScope
import org.example.project.testutils.seed.services.rotationAssignmentService
import org.example.project.testutils.seed.services.setRotationPool
import org.example.project.utils.errorHandling.RetryConfig
import org.example.project.utils.errorHandling.withRetryThrows
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import org.koin.core.context.startKoin
import org.koin.core.context.stopKoin
import java.util.concurrent.CountDownLatch
import kotlin.test.assertNotEquals

/**
 * emu20 NOTE-r on real PostgreSQL: two station opens a second apart went to the same waiter.
 *
 * H2 could not show this, because the danger is Postgres REPEATABLE READ — the isolation `createOrder`
 * runs its table open under. A FOR UPDATE row lock alone does not refresh a REPEATABLE READ snapshot;
 * what makes the locked cursor read safe is that the first pick genuinely UPDATED the row, so the
 * second transaction's `SELECT … FOR UPDATE` fails with a serialization error (40001) and
 * `withRetryThrows` re-runs it on a fresh snapshot that sees the committed cursor.
 *
 * The scenario, step by step, each pick in its own REPEATABLE READ transaction wrapped in the same
 * retry `createOrder` uses:
 *  1. both transactions take their snapshot (a first read) before either picks;
 *  2. A picks and stays uncommitted;
 *  3. another request reloads the shared configuration cache in its own transaction — which cannot
 *     see A's uncommitted cursor (the takeaway in the QA burst);
 *  4. B picks while A is still open; then A commits.
 *
 * Before the fix B read the cursor from that reloaded cache and handed out A's employee again.
 *
 * On TestDb since step 5 (S4l; was `postgresTest` over an Exposed-built schema): the fresh-install baseline, each
 * table open a REPEATABLE READ write transaction of the engine's transactor, and `ShopConfigurationManager` on a Koin
 * of the repository layer over the same engine.
 */
@Tag("testdb")
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
@DisplayName("Round-robin picks are distinct on real PostgreSQL (emu20 NOTE-r)")
class RotationPickPostgresConcurrencyTest {
    private lateinit var db: TestDbScope
    private lateinit var service: RotationAssignmentServiceImpl

    @BeforeAll
    fun startDatabase() {
        db = TestDbScope.open()
        stopKoin()
        // ShopConfigurationManager takes its rotation-cursor advisory lock from the engine and resolves the first shop
        // and its configuration through the repositories: the repository layer over the test engine.
        startKoin { modules(serializationModule, reposModuleOn { db.engine }) }
        service = db.rotationAssignmentService()

        db.seed.shop()
        (1..3).forEach { n ->
            val employee = db.seed.cashier(employeeNumber = "K00$n", username = "pool$n")
            db.setRotationPool(employee.id, inPool = true)
        }
    }

    @AfterAll
    fun stopDatabase() {
        stopKoin()
        db.close()
    }

    /** One table open's transaction: snapshot first, as `createOrder` reads config before it picks. */
    private suspend fun openTable(
        snapshotsTaken: CountDownLatch,
        beforePick: CompletableDeferred<Unit>?,
        afterPick: CompletableDeferred<Unit>?,
        beforeCommit: CompletableDeferred<Unit>?,
    ): String =
        withRetryThrows(operationName = "rotationPickPostgresTest", config = RetryConfig.AGGRESSIVE) {
            db.engine.transactor.run(write = true, isolation = Isolation.REPEATABLE_READ) {
                db.seed.repository<ShopInfoRepository>().findAll()
                snapshotsTaken.countDown()
                snapshotsTaken.await()
                runBlocking { beforePick?.await() }
                val picked = service.pickInTransaction().employeeNumber
                afterPick?.complete(Unit)
                runBlocking { beforeCommit?.await() }
                picked
            }
        }

    @OptIn(DelicateCoroutinesApi::class)
    @Test
    fun `two concurrent table opens with a cache reload in between pick different employees`() =
        runBlocking {
            ShopConfigurationManager.setOrderRotationCursor(null)
            ShopConfigurationManager.refreshConfiguration()

            val snapshotsTaken = CountDownLatch(2)
            val aPicked = CompletableDeferred<Unit>()
            val staleReloadDone = CompletableDeferred<Unit>()
            val releaseA = CompletableDeferred<Unit>()

            withTimeout(60_000) {
                val a = GlobalScope.async(Dispatchers.IO) { openTable(snapshotsTaken, null, aPicked, releaseA) }
                val b = GlobalScope.async(Dispatchers.IO) { openTable(snapshotsTaken, staleReloadDone, null, null) }

                aPicked.await()
                // Another request reloads the shared config in its own transaction while A is open.
                GlobalScope.async(Dispatchers.IO) { ShopConfigurationManager.refreshConfiguration() }.await()
                staleReloadDone.complete(Unit)
                // Let B reach the cursor (blocked on A's row lock, or done reading a stale cache).
                delay(1_500)
                releaseA.complete(Unit)

                val first = a.await()
                val second = b.await()
                assertNotEquals(first, second, "both table opens went to $first")
            }
        }
}
