package org.example.project.db.sqlite

import org.example.project.db.LockKey
import org.example.project.db.WriteLock

/**
 * No-op: a write transaction is opened as `BEGIN IMMEDIATE` (see [SqliteTransactor]), which already
 * serialises all writers, so there is nothing further to lock.
 *
 * [withSessionLock] runs its block directly for the same reason: each of the block's write transactions takes the
 * writer lock at its `BEGIN IMMEDIATE`, before its first read, so its view already includes every earlier writer.
 */
class SqliteWriteLock : WriteLock {
    override fun lock(key: LockKey) = Unit

    override suspend fun <T> withSessionLock(
        key: LockKey,
        block: suspend () -> T,
    ): T = block()
}
