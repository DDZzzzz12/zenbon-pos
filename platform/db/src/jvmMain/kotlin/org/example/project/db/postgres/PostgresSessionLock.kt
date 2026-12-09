package org.example.project.db.postgres

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import org.example.project.db.LockKey
import java.sql.Connection
import java.sql.PreparedStatement

/**
 * A session-level advisory lock (`pg_advisory_lock`) on [LockKey.id], held by one connection of [dataSource] for the
 * whole of [withLock]'s block, with every transaction the block opens through [dataSource] running on that same
 * connection ([ConnectionPinningDataSource]).
 *
 * The order on the connection is: `pg_advisory_lock` in autocommit, so no transaction and no snapshot exist while it
 * waits; then the block's transactions, each `BEGIN … COMMIT/ROLLBACK`, each taking its snapshot after the lock was
 * granted; then `pg_advisory_unlock`. Same key space as `pg_advisory_xact_lock` ([PostgresWriteLock.lock]): the two
 * conflict across sessions and are granted at once within one.
 *
 * **Nothing stays held.** The unlock runs on every exit of the block (return, exception, cancellation) under
 * `NonCancellable`, and is followed by a check of `pg_locks` for this backend: a session lock counts re-entry, so any
 * hold left (of any key) is released with `pg_advisory_unlock_all`. When the connection cannot be shown to hold
 * nothing (the unlock fails or reports the lock was not held, a hold survives, or a lease could not restore its
 * session state), or the wait for the lock is cancelled or fails, the connection is discarded: its physical connection is
 * closed, which ends the backend and every advisory lock it held, so a pool can never lend it out again still holding
 * one (HikariCP evicts a connection whose physical connection is closed when it is returned). A cancellation while
 * waiting cancels the waiting statement (a Postgres cancel request).
 */
class PostgresSessionLock(
    private val dataSource: ConnectionPinningDataSource,
) : SessionLock {
    override suspend fun <T> withLock(
        key: LockKey,
        block: suspend () -> T,
    ): T {
        val connection = acquire(key)
        var pinned: PinnedConnection? = null
        try {
            currentCoroutineContext().ensureActive()
            pinned = withContext(NonCancellable + Dispatchers.IO) { PinnedConnection(connection) }
            return withContext(dataSource.pinning(pinned)) { block() }
        } finally {
            withContext(NonCancellable + Dispatchers.IO) {
                if (pinned?.stateUnknown == true) discard(connection) else release(connection, key)
            }
        }
    }

    /** The connection holding [key]; on any failure or cancellation, the connection is discarded and nothing is held. */
    private suspend fun acquire(key: LockKey): Connection {
        val (connection, statement) = withContext(NonCancellable + Dispatchers.IO) { open(key) }
        // Not a child of the caller: a cancelled caller stops waiting for it, never interrupts it mid-call.
        val waiting = CoroutineScope(Dispatchers.IO).async { statement.use { it.executeQuery().close() } }
        try {
            waiting.await()
            return connection
        } catch (e: Throwable) {
            withContext(NonCancellable + Dispatchers.IO) {
                if (waiting.isActive) runCatching { statement.cancel() }
                runCatching { waiting.await() }
                discard(connection)
            }
            throw e
        }
    }

    private fun open(key: LockKey): Pair<Connection, PreparedStatement> {
        val connection = dataSource.unpinnedConnection()
        try {
            connection.autoCommit = true
            val statement = connection.prepareStatement(LOCK_SQL).apply { setLong(1, key.id) }
            return connection to statement
        } catch (e: Throwable) {
            discard(connection)
            throw e
        }
    }

    private fun release(
        connection: Connection,
        key: LockKey,
    ) {
        val unlocked =
            runCatching {
                // The block's transactions have ended; a rollback of nothing is harmless, and committing something
                // left open (setAutoCommit(true) would) never is.
                if (!connection.autoCommit) connection.rollback()
                connection.autoCommit = true
                val released =
                    connection.prepareStatement(UNLOCK_SQL).use { st ->
                        st.setLong(1, key.id)
                        st.executeQuery().use { rs -> rs.next() && rs.getBoolean(1) }
                    }
                // A session advisory lock counts re-entry, so one unlock may leave a hold of this or another key.
                // Nothing this backend still holds may reach the pool: release it all, then make sure.
                released && (advisoryLocksHeld(connection) == 0 || (unlockAll(connection) && advisoryLocksHeld(connection) == 0))
            }.getOrDefault(false)
        if (unlocked) {
            runCatching { connection.close() }.onFailure { discard(connection) }
        } else {
            discard(connection)
        }
    }

    /** The advisory locks (any key, any level) this connection's backend holds. */
    private fun advisoryLocksHeld(connection: Connection): Int =
        connection.createStatement().use { st ->
            st.executeQuery(HELD_SQL).use { rs ->
                rs.next()
                rs.getInt(1)
            }
        }

    private fun unlockAll(connection: Connection): Boolean =
        connection.createStatement().use { st ->
            st.executeQuery(UNLOCK_ALL_SQL).close()
            true
        }

    /** Closes the physical connection, which ends its backend and every advisory lock it held, then the handle. */
    private fun discard(connection: Connection) {
        runCatching { connection.unwrap(Connection::class.java).close() }
        runCatching { connection.close() }
    }

    private companion object {
        const val LOCK_SQL = "SELECT pg_advisory_lock(?)"
        const val UNLOCK_SQL = "SELECT pg_advisory_unlock(?)"
        const val UNLOCK_ALL_SQL = "SELECT pg_advisory_unlock_all()"
        const val HELD_SQL = "SELECT count(*) FROM pg_locks WHERE locktype = 'advisory' AND pid = pg_backend_pid()"
    }
}
