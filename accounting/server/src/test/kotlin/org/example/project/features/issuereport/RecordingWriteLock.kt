package org.example.project.features.issuereport

import org.example.project.db.LockKey
import org.example.project.db.WriteLock
import java.util.Collections

/** A [WriteLock] that records every key it was asked for, in order, and then takes it on [delegate]. */
class RecordingWriteLock(
    private val delegate: WriteLock,
) : WriteLock {
    private val recorded: MutableList<LockKey> = Collections.synchronizedList(mutableListOf())

    /** The keys taken so far, in call order. */
    val keys: List<LockKey> get() = synchronized(recorded) { recorded.toList() }

    override fun lock(key: LockKey) {
        recorded += key
        delegate.lock(key)
    }

    override suspend fun <T> withSessionLock(
        key: LockKey,
        block: suspend () -> T,
    ): T {
        recorded += key
        return delegate.withSessionLock(key, block)
    }
}
