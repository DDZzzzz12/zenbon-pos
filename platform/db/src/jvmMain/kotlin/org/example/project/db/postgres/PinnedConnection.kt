package org.example.project.db.postgres

import java.lang.reflect.InvocationTargetException
import java.lang.reflect.Proxy
import java.sql.Connection
import java.util.concurrent.atomic.AtomicBoolean

/**
 * The connection a [PostgresSessionLock] holds its lock on, lent to the block's transactions one at a time.
 *
 * [lease] returns a view of [connection] whose `close()` gives it back instead of closing it, so the transaction
 * library's close at the end of each transaction keeps the connection, and the lock, alive. A second lease while one
 * is out is refused: two transactions at once on one connection would be one transaction, and a second connection
 * would hold none of the lock.
 *
 * **Each lease starts from the same session state.** On give-back the connection's autocommit, transaction isolation and
 * read-only flag are put back to what they were when it was pinned (the pool's defaults), as a pool would on return. A
 * transaction library that skips setting a level equal to the one it believes the connection has (as Exposed did) would
 * otherwise run a READ COMMITTED transaction at the REPEATABLE READ the previous lease left behind. When that restore
 * fails, [stateUnknown] is set and the session lock discards the connection instead of returning it to the pool.
 */
internal class PinnedConnection(
    private val connection: Connection,
) {
    private val leased = AtomicBoolean(false)
    private val autoCommit = connection.autoCommit
    private val isolation = connection.transactionIsolation
    private val readOnly = connection.isReadOnly
    private val broken = AtomicBoolean(false)

    /** A give-back could not restore the connection's session state; it must not reach the pool. */
    val stateUnknown: Boolean get() = broken.get()

    fun lease(): Connection {
        check(leased.compareAndSet(false, true)) {
            "a second connection was requested while a session lock's connection is in use by a transaction: " +
                "run the transactions under a session lock one at a time"
        }
        val returned = AtomicBoolean(false)
        return Proxy.newProxyInstance(Connection::class.java.classLoader, arrayOf(Connection::class.java)) { proxy, method, args ->
            when (method.name) {
                "close" -> {
                    if (returned.compareAndSet(false, true)) {
                        restoreSessionState()
                        leased.set(false)
                    }
                    null
                }
                "isClosed" -> returned.get() || connection.isClosed
                "equals" -> proxy === args?.get(0)
                "hashCode" -> System.identityHashCode(proxy)
                "toString" -> "PinnedConnection($connection)"
                else -> {
                    check(!returned.get()) { "the session lock's connection was used after its transaction gave it back" }
                    try {
                        method.invoke(connection, *(args ?: emptyArray()))
                    } catch (e: InvocationTargetException) {
                        throw e.targetException
                    }
                }
            }
        } as Connection
    }

    /** Puts autocommit, isolation and read-only back to their pinned values; any transaction left open is rolled back. */
    private fun restoreSessionState() {
        runCatching {
            if (!connection.autoCommit) connection.rollback()
            if (connection.transactionIsolation != isolation) connection.transactionIsolation = isolation
            if (connection.isReadOnly != readOnly) connection.isReadOnly = readOnly
            if (connection.autoCommit != autoCommit) connection.autoCommit = autoCommit
        }.onFailure { broken.set(true) }
    }
}
