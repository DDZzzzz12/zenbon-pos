package org.example.project.db

/** Runs a unit of database work in one transaction. */
interface Transactor {
    /**
     * Runs [block] in a transaction and returns its result. The call suspends at the boundary (waiting
     * for a connection or the SQLite writer); [block] itself must not suspend, it runs blocking inside
     * the transaction. SQLite ignores [isolation]: its writes are fully serialised.
     */
    suspend fun <T> run(
        write: Boolean = false,
        isolation: Isolation = Isolation.READ_COMMITTED,
        block: () -> T,
    ): T

    /**
     * Runs [block] in its own write transaction that commits whatever happens to a transaction the
     * caller may hold; for the audit row of a failed operation. On SQLite, calling it on a thread that
     * already has an open transaction throws [IllegalStateException]: the second writer would wait on
     * the first forever.
     */
    suspend fun <T> runIndependent(block: () -> T): T

    /**
     * True while the calling thread holds a transaction this transactor opened (a [run] or [runIndependent] block
     * runs on it). For a caller that must not run inside one, such as TSE signing (E2E R2-7).
     */
    fun isInTransaction(): Boolean
}
