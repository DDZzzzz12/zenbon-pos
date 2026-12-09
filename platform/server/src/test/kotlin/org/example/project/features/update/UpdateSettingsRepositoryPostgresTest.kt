package org.example.project.features.update

import app.cash.sqldelight.db.QueryResult
import app.cash.sqldelight.db.SqlCursor
import kotlinx.coroutines.runBlocking
import org.example.project.db.DatabaseEngine
import org.example.project.db.postgres.PostgresEngine
import org.example.project.db.testing.EmbeddedPostgresServer
import org.example.project.db.testing.ScratchDdl
import org.example.project.features.update.data.crypto.TokenCipher
import org.example.project.features.update.data.service.UpdateSettingsServiceImpl
import org.example.project.features.update.domain.models.UpdateChannel
import org.example.project.features.update.domain.models.UpdateSettings
import org.example.project.features.update.domain.repository.UpdateSettingsRepository
import org.example.project.features.update.domain.repository.UpdateSettingsRow
import org.junit.jupiter.api.Test
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * Runs [UpdateSettingsRepositoryContract] on PostgreSQL: a fresh embedded database per test with the
 * production-shaped schema from `:platform-pgcheck` (path from the `platform.pgSchema` system property).
 */
class UpdateSettingsRepositoryPostgresTest : UpdateSettingsRepositoryContract() {
    override fun newEngine(): DatabaseEngine {
        val dataSource = EmbeddedPostgresServer.newDatabase()
        val schema = File(requireNotNull(System.getProperty("platform.pgSchema")) { "platform.pgSchema is not set" })
        dataSource.connection.use { it.createStatement().execute(ScratchDdl.fromSq(schema)) }
        return PostgresEngine(dataSource)
    }

    /**
     * Review Focus 4: two first loads on a fresh install. The first creates the row under the
     * update-settings row lock and holds its transaction open; the second, started meanwhile, cannot see
     * the uncommitted row, so it takes the write path too and must wait on the lock rather than run into
     * the singleton primary key. Once the first commits, the second's insert-if-absent sees the row (READ
     * COMMITTED: a fresh snapshot per statement) and inserts nothing: both loads succeed, one row exists.
     */
    @Test
    fun `two first loads on an empty table both succeed, the second waiting on the row lock`() {
        val firstLoading = CountDownLatch(1)
        val holding =
            object : UpdateSettingsRepository by repository {
                private val calls = AtomicInteger()

                override fun load(): UpdateSettingsRow {
                    val row = repository.load()
                    if (calls.incrementAndGet() == 1) {
                        firstLoading.countDown()
                        // Hold the uncommitted row (and the lock) while the second load runs into it.
                        Thread.sleep(HOLD_MILLIS)
                    }
                    return row
                }
            }
        val service = UpdateSettingsServiceImpl(holding, TokenCipher(TokenCipher.generateKeyBase64()), engine.transactor, engine.writeLock)
        val pool = Executors.newFixedThreadPool(2)
        try {
            val first = pool.submit<UpdateSettings> { runBlocking { service.load() } }
            check(firstLoading.await(10, TimeUnit.SECONDS)) { "the first load never created the row" }
            val second = pool.submit<UpdateSettings> { runBlocking { service.load() } }

            val sawWaiter = pollForLockWaiter(HOLD_MILLIS)
            val a = first.get(30, TimeUnit.SECONDS)
            val b = second.get(30, TimeUnit.SECONDS)

            assertTrue(sawWaiter, "the second load must have waited on advisory lock $ROW_LOCK_ID")
            assertEquals(UpdateChannel.PUBLIC, a.channel)
            assertEquals(a, b)
            assertEquals(1L, rowCount())
        } finally {
            pool.shutdownNow()
        }
    }

    /** True once `pg_locks` shows a session waiting (not granted) for the update-settings row lock. */
    private fun pollForLockWaiter(withinMillis: Long): Boolean {
        val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(withinMillis)
        while (System.nanoTime() < deadline) {
            if (lockWaiters() > 0L) return true
            Thread.sleep(POLL_MILLIS)
        }
        return false
    }

    private fun lockWaiters(): Long =
        runBlocking {
            engine.transactor.run {
                val count = { cursor: SqlCursor ->
                    cursor.next()
                    QueryResult.Value(cursor.getLong(0)!!)
                }
                engine.driver
                    .executeQuery(
                        null,
                        "SELECT COUNT(*) FROM pg_locks WHERE locktype = 'advisory' AND NOT granted " +
                            "AND classid = 0 AND objid = $ROW_LOCK_ID",
                        count,
                        0,
                    ).value
            }
        }

    private companion object {
        const val HOLD_MILLIS = 1_500L
        const val POLL_MILLIS = 50L
        const val ROW_LOCK_ID = 1002L
    }
}
