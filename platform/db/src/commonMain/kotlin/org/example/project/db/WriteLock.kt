package org.example.project.db

/** Application-level mutual exclusion between writers. */
interface WriteLock {
    /** Must be called inside a write transaction; the lock is held until that transaction ends. */
    fun lock(key: LockKey)

    /**
     * Runs [block] holding [key] from before its first transaction begins until after its last one ends, across
     * every transaction (and every retry attempt) [block] opens through this engine's [Transactor]. Call it with no
     * transaction open.
     *
     * This is for a REPEATABLE READ writer: such a transaction's snapshot is fixed by its first statement, so a
     * [lock] taken as that statement is granted only after the snapshot was taken, and every writer that held [key]
     * in the meantime is invisible to it. With [withSessionLock] the snapshot of every transaction in [block] is
     * taken after the lock was granted.
     *
     * Conflicts with [lock] of the same key in any other transaction; a [lock] of the same key inside [block] is
     * granted at once. Released on every exit of [block]: return, exception and cancellation. A cancellation while
     * waiting for the lock leaves nothing held. [block] runs its transactions one at a time.
     */
    suspend fun <T> withSessionLock(
        key: LockKey,
        block: suspend () -> T,
    ): T
}
