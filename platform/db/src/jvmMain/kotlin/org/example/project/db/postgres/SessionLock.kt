package org.example.project.db.postgres

import org.example.project.db.LockKey

/**
 * The session-level half of [PostgresWriteLock] ([org.example.project.db.WriteLock.withSessionLock]): an advisory lock
 * held by one connection across several transactions, which run on that same connection. [PostgresSessionLock] is the
 * implementation over a [ConnectionPinningDataSource].
 */
interface SessionLock {
    suspend fun <T> withLock(
        key: LockKey,
        block: suspend () -> T,
    ): T
}
