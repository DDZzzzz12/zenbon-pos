package org.example.project.db.postgres

import kotlinx.coroutines.asContextElement
import java.sql.Connection
import javax.sql.DataSource
import kotlin.coroutines.CoroutineContext

/**
 * A [DataSource] that, inside a [PostgresSessionLock], hands the locking coroutine the connection that holds the lock
 * instead of a new one from [delegate]. Everywhere else it is [delegate] unchanged.
 *
 * The pin is a thread-local carried by the coroutine context ([pinning]), so it follows the coroutine onto every
 * thread it resumes on (`withContext(Dispatchers.IO)` included) and nothing else sees it, with one exception: a
 * coroutine started `Dispatchers.Unconfined` or `CoroutineStart.UNDISPATCHED` from inside the pinned block resumes
 * inline on the pinned thread with the pin still installed, and would lease the lock's connection as if it were the
 * block. Never start such a
 * coroutine that opens a transaction from inside a session lock. Connect the library that
 * opens the transactions (SQLDelight's JDBC driver) through this data source, never
 * through [delegate] directly, or a session lock's transactions run on another connection.
 */
class ConnectionPinningDataSource(
    private val delegate: DataSource,
) : DataSource by delegate {
    private val pinned = ThreadLocal<PinnedConnection?>()

    override fun getConnection(): Connection = pinned.get()?.lease() ?: delegate.connection

    override fun getConnection(
        username: String?,
        password: String?,
    ): Connection = pinned.get()?.lease() ?: delegate.getConnection(username, password)

    /**
     * A connection of [delegate], never a pinned one; the caller closes it. Refused under a pin: session locks do not
     * nest, and a second one of the same key, on another connection, would wait for the first forever.
     */
    internal fun unpinnedConnection(): Connection {
        check(pinned.get() == null) { "a session lock was requested while this coroutine already holds one" }
        return delegate.connection
    }

    /** The context element under which [getConnection] lends [connection] instead of opening one. */
    internal fun pinning(connection: PinnedConnection): CoroutineContext.Element = pinned.asContextElement(connection)
}
