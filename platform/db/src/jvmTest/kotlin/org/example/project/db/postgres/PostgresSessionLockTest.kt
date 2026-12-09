package org.example.project.db.postgres

import app.cash.sqldelight.db.QueryResult
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.example.project.db.Isolation
import org.example.project.db.LockKey
import org.example.project.db.testing.EmbeddedPostgresServer
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import java.sql.Connection
import java.util.concurrent.TimeUnit
import javax.sql.DataSource
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * [org.example.project.db.WriteLock.withSessionLock] on PostgreSQL: one connection takes the advisory lock, runs every
 * transaction of the block and unlocks; a REPEATABLE READ snapshot inside the block is taken after the lock was
 * granted; and no exit path (return, exception, cancellation while waiting, an unlock that cannot be shown to work)
 * leaves the lock held. Observed from separate connections through `pg_locks` and `pg_stat_activity`.
 */
@Timeout(value = 60, unit = TimeUnit.SECONDS, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
class PostgresSessionLockTest {
    private val dataSource: DataSource = EmbeddedPostgresServer.newDatabase()
    private val engine = PostgresEngine(dataSource)
    private val key = LockKey(KEY, "test.session")

    @AfterEach
    fun cleanUp() = engine.close()

    @Test
    fun `every transaction of the block runs on the connection holding the lock`() =
        runBlocking {
            val (pids, holders) =
                engine.writeLock.withSessionLock(key) {
                    val first = engine.transactor.run(write = true, isolation = Isolation.REPEATABLE_READ) { backendPid() }
                    val second = engine.transactor.run(write = true) { backendPid() }
                    listOf(first, second) to holders()
                }
            assertEquals(1, pids.distinct().size, "both transactions on one backend: $pids")
            assertEquals(listOf(pids.first()), holders, "the lock is granted to that backend")
            assertEquals(emptyList(), holders(), "released after the block")
        }

    @Test
    fun `a REPEATABLE READ snapshot inside the block sees a writer that held the key while it waited`() =
        runBlocking {
            exec("CREATE TABLE seen (id INT)")
            side { writer ->
                writer.autoCommit = false
                writer.createStatement().use { it.execute("SELECT pg_advisory_xact_lock($KEY)") }
                val counted =
                    async(Dispatchers.IO) {
                        engine.writeLock.withSessionLock(key) {
                            engine.transactor.run(write = true, isolation = Isolation.REPEATABLE_READ) { count("seen") }
                        }
                    }
                awaitWaiters(1)
                writer.createStatement().use { it.execute("INSERT INTO seen VALUES (1)") }
                writer.commit()
                assertEquals(1L, withTimeout(WAIT_MS) { counted.await() }, "the snapshot follows the lock")
            }
        }

    @Test
    fun `the session lock conflicts with the transaction lock of the same key and not another key`() =
        runBlocking {
            engine.writeLock.withSessionLock(key) {
                side { other ->
                    other.autoCommit = false
                    assertFalse(tryXactLock(other, KEY), "another session cannot take the same key")
                    assertTrue(tryXactLock(other, KEY + 1), "another key is free")
                    other.rollback()
                }
                val reentrant =
                    engine.transactor.run(write = true) {
                        engine.writeLock.lock(key)
                        true
                    }
                assertTrue(reentrant, "the transaction lock of the same key is granted at once inside the block")
            }
            assertEquals(emptyList(), holders(), "nothing held afterwards")
        }

    @Test
    fun `a block that throws releases the lock and its connection is reusable`() =
        runBlocking {
            assertFailsWith<IllegalStateException> {
                engine.writeLock.withSessionLock(key) {
                    engine.transactor.run(write = true) { backendPid() }
                    error("boom")
                }
            }
            assertEquals(emptyList(), holders(), "released after the failure")
            assertEquals("ok", engine.writeLock.withSessionLock(key) { "ok" }, "the key can be taken again")
        }

    @Test
    fun `cancelled while waiting for the lock leaves nothing held or waiting`() =
        runBlocking {
            side { holder ->
                holder.autoCommit = false
                holder.createStatement().use { it.execute("SELECT pg_advisory_xact_lock($KEY)") }
                val entered = CompletableDeferred<Unit>()
                val waiting = async(Dispatchers.IO) { engine.writeLock.withSessionLock(key) { entered.complete(Unit) } }
                awaitWaiters(1)
                withTimeout(WAIT_MS) { waiting.cancelAndJoin() }
                assertEquals(0, waiters(), "the cancelled wait is gone")
                assertEquals(listOf(pidOf(holder)), holders(), "only the side session holds the key")
                holder.rollback()
                assertFalse(entered.isCompleted, "the block never ran")
            }
            assertEquals(emptyList(), holders(), "nothing held afterwards")
        }

    @Test
    fun `when the unlock cannot be shown to release the lock the connection is discarded`() =
        runBlocking {
            val pid =
                engine.writeLock.withSessionLock(key) {
                    engine.transactor.run(write = true) {
                        // The lock is gone behind the session lock's back, so its unlock reports false.
                        text("SELECT pg_advisory_unlock_all()::text")
                        backendPid()
                    }
                }
            withTimeout(WAIT_MS) {
                while (pid in activePids()) delay(POLL_MS)
            }
            assertFalse(pid in activePids(), "the backend that held the lock is gone")
            assertEquals(emptyList(), holders(), "nothing held")
        }

    @Test
    fun `a READ COMMITTED transaction after a REPEATABLE READ one in the block runs READ COMMITTED`() =
        runBlocking {
            val levels =
                engine.writeLock.withSessionLock(key) {
                    listOf(
                        engine.transactor.run(write = true, isolation = Isolation.REPEATABLE_READ) { text("SHOW transaction_isolation") },
                        engine.transactor.run(write = true) { text("SHOW transaction_isolation") },
                    )
                }
            assertEquals(listOf("repeatable read", "read committed"), levels)
        }

    @Test
    fun `a session lock re-entered inside the block is fully released`() =
        runBlocking {
            engine.writeLock.withSessionLock(key) {
                // A second session-level hold of the same key on the same backend: Postgres counts it.
                engine.transactor.run(write = true) { text("SELECT pg_advisory_lock($KEY)::text") }
                assertEquals(1, holders().size, "one backend, holding the key twice")
            }
            assertEquals(emptyList(), holders(), "both holds are gone")
        }

    @Test
    fun `session locks do not nest`() =
        runBlocking {
            assertFailsWith<IllegalStateException> {
                engine.writeLock.withSessionLock(key) { engine.writeLock.withSessionLock(LockKey(KEY + 1, "other")) { Unit } }
            }
            assertEquals(emptyList(), holders(), "nothing held after the refusal")
        }

    // ── helpers ────────────────────────────────────────────────────────────────────────────────

    private fun exec(sql: String) {
        engine.driver.execute(null, sql, 0)
    }

    private fun text(sql: String): String =
        engine.driver
            .executeQuery(
                null,
                sql,
                { cursor ->
                    cursor.next()
                    QueryResult.Value(cursor.getString(0)!!)
                },
                0,
            ).value

    private fun backendPid(): Int = text("SELECT pg_backend_pid()::text").toInt()

    private fun count(table: String): Long = text("SELECT COUNT(*)::text FROM $table").toLong()

    private suspend fun <T> side(block: suspend (Connection) -> T): T = dataSource.connection.use { block(it) }

    private fun tryXactLock(
        connection: Connection,
        id: Long,
    ): Boolean = connection.createStatement().use { st -> st.executeQuery("SELECT pg_try_advisory_xact_lock($id)").use { rs -> rs.next() && rs.getBoolean(1) } }

    private fun pidOf(connection: Connection): Int =
        connection.createStatement().use { st ->
            st.executeQuery("SELECT pg_backend_pid()").use { rs ->
                rs.next()
                rs.getInt(1)
            }
        }

    /** The backends granted advisory key [KEY] in this database, observed from a connection of its own. */
    private fun holders(): List<Int> = ints("SELECT pid FROM pg_locks WHERE $KEY_PREDICATE AND granted ORDER BY pid")

    private fun waiters(): Int = ints("SELECT pid FROM pg_locks WHERE $KEY_PREDICATE AND NOT granted").size

    private fun activePids(): List<Int> = ints("SELECT pid FROM pg_stat_activity WHERE datname = current_database()")

    private fun ints(sql: String): List<Int> =
        dataSource.connection.use { c ->
            c.createStatement().use { st -> st.executeQuery(sql).use { rs -> buildList { while (rs.next()) add(rs.getInt(1)) } } }
        }

    private suspend fun awaitWaiters(n: Int) {
        withTimeout(WAIT_MS) {
            while (waiters() != n) delay(POLL_MS)
        }
    }

    private companion object {
        const val KEY = 777_001L
        const val KEY_PREDICATE =
            "locktype = 'advisory' AND classid = 0 AND objid = $KEY AND objsubid = 1 " +
                "AND database = (SELECT oid FROM pg_database WHERE datname = current_database())"
        const val WAIT_MS = 15_000L
        const val POLL_MS = 20L
    }
}
