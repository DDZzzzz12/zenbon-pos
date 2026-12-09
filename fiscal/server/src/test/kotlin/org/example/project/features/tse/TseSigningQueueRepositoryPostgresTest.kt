package org.example.project.features.tse

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.datetime.LocalDateTime
import org.example.project.core.domain.enums.tse.TseSigningStatus
import org.example.project.db.DatabaseEngine
import org.example.project.db.FiscalPgSchema
import org.example.project.db.postgres.PostgresEngine
import org.example.project.db.testing.EmbeddedPostgresServer
import org.junit.jupiter.api.Test
import java.sql.Connection
import javax.sql.DataSource
import kotlin.test.assertEquals
import kotlin.test.assertNotNull

/**
 * Runs [TseSigningQueueRepositoryContract] on PostgreSQL: a fresh embedded database per test with the
 * production-shaped schema from `:fiscal-pgcheck` ([FiscalPgSchema]).
 *
 * Also races a mark against a concurrent writer on two connections (follow-up 3). The side connection plays the
 * worker: it updates the row and holds its row lock uncommitted while the repository call, on the engine's own
 * connection, waits on that lock; `pg_stat_activity` shows the wait, so the interleaving is forced, not hoped for. A
 * whole-row write-back read the row before the lock and wrote the stale columns back after it, losing the worker's
 * `retry_count` increment or its `tse_transaction_id`; a mark that writes only its own columns keeps both.
 */
class TseSigningQueueRepositoryPostgresTest : TseSigningQueueRepositoryContract() {
    private lateinit var dataSource: DataSource

    override fun newEngine(): DatabaseEngine {
        dataSource = EmbeddedPostgresServer.newDatabase()
        FiscalPgSchema.create(dataSource)
        return PostgresEngine(dataSource)
    }

    @Test
    fun `an operator status change racing the worker keeps the worker's retry increment`() {
        seedRow(retryCount = 2)

        raceWith("UPDATE tse_signing_queue SET signing_status = 'QUEUED', retry_count = retry_count + 1 WHERE id = 1") {
            repository.updateStatus(1, TseSigningStatus.PENDING)
        }

        val stored = assertNotNull(inTransaction { repository.findById(1) })
        assertEquals(3, stored.retryCount, "the worker's increment committed while the operator's change waited")
        assertEquals(TseSigningStatus.PENDING, stored.signingStatus, "the operator's change ran last")
    }

    @Test
    fun `a cancel racing the worker's signature keeps the transaction link`() {
        execute("INSERT INTO tse_transaction (id, tse_mode, \"state\") VALUES (7, 'NORMAL', 'FINISHED')")
        seedRow(retryCount = 1)

        raceWith("UPDATE tse_signing_queue SET signing_status = 'SIGNED', tse_transaction_id = 7 WHERE id = 1") {
            repository.cancel(1)
        }

        val stored = assertNotNull(inTransaction { repository.findById(1) })
        assertEquals(7L, stored.tseTransactionId, "the signature's link committed while the cancel waited")
        assertEquals(1, stored.retryCount)
    }

    @Test
    fun `two counted failures racing each other both count`() {
        seedRow(retryCount = 4)

        raceWith("UPDATE tse_signing_queue SET retry_count = retry_count + 1 WHERE id = 1") {
            repository.markForRetry(1, "lost", "TSE_COMMUNICATION_TIMEOUT", LocalDateTime(2030, 1, 1, 0, 0))
        }

        assertEquals(6, assertNotNull(inTransaction { repository.findById(1) }).retryCount)
    }

    private fun seedRow(retryCount: Int) =
        execute(
            "INSERT INTO tse_signing_queue (id, reference_id, entity_type, process_type, process_data, client_id, " +
                "signing_status, retry_count, max_retries, created_at, priority) VALUES (1, '79', 'BILL', " +
                "'Kassenbeleg-V1', 'data', 'TERM-1', 'PROCESSING', $retryCount, 10, '2026-03-05 09:00:00', 1)",
        )

    /**
     * Runs [workerSql] on a side connection and keeps its transaction open; runs [mark] in the engine's transaction
     * meanwhile, waits until it blocks on the row lock, then commits the side connection and lets [mark] finish.
     */
    private fun raceWith(
        workerSql: String,
        mark: () -> Any?,
    ) = runBlocking {
        dataSource.connection.use { side ->
            side.autoCommit = false
            side.prepareStatement(workerSql).use { assertEquals(1, it.executeUpdate()) }
            val marked = async(Dispatchers.IO) { engine.transactor.run(write = true) { mark() } }
            try {
                withTimeout(30_000) { while (lockWaiters() < 1) delay(20) }
                side.commit()
            } catch (failure: Throwable) {
                side.rollback()
                throw failure
            }
            marked.await()
        }
    }

    /** Backends waiting on a lock in a `tse_signing_queue` statement; a fresh connection per poll. */
    private fun lockWaiters(): Int =
        dataSource.connection.use { conn: Connection ->
            conn
                .prepareStatement(
                    "SELECT COUNT(*) FROM pg_stat_activity WHERE wait_event_type = 'Lock' " +
                        "AND query LIKE '%tse_signing_queue%' AND pid <> pg_backend_pid()",
                ).use { st -> st.executeQuery().use { rs -> if (rs.next()) rs.getInt(1) else 0 } }
        }
}
