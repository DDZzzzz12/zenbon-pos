package org.example.project.db.postgres

import app.cash.sqldelight.db.QueryResult
import app.cash.sqldelight.db.SqlDriver
import org.example.project.db.LockKey
import org.example.project.db.WriteLock

/**
 * Transaction-scoped advisory lock (`pg_advisory_xact_lock`) on [LockKey.id], run through [driver].
 *
 * Precondition: call it inside a transaction (e.g. within `Transactor.run`). In autocommit the lock is
 * released when the statement ends, so calling it outside a transaction gives no protection at all.
 * There is deliberately no runtime check: the driver may be bound to a transaction SQLDelight cannot see.
 *
 * [withSessionLock] is the session-level form of the same key ([sessionLock]); the two forms conflict across
 * sessions and are granted at once within one session.
 */
class PostgresWriteLock(
    private val driver: SqlDriver,
    private val sessionLock: SessionLock,
) : WriteLock {
    override fun lock(key: LockKey) {
        driver
            .executeQuery(
                null,
                "SELECT pg_advisory_xact_lock(?)",
                { QueryResult.Unit },
                1,
            ) { bindLong(0, key.id) }
            .value
    }

    override suspend fun <T> withSessionLock(
        key: LockKey,
        block: suspend () -> T,
    ): T = sessionLock.withLock(key, block)
}
