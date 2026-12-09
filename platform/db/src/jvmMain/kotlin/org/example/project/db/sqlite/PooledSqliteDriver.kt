package org.example.project.db.sqlite

import app.cash.sqldelight.Query
import app.cash.sqldelight.driver.jdbc.ConnectionManager.Transaction
import app.cash.sqldelight.driver.jdbc.JdbcDriver
import java.sql.Connection
import java.sql.DriverManager
import java.util.Collections
import java.util.Properties
import java.util.concurrent.ConcurrentLinkedDeque

/**
 * The server's SQLite driver: SQLDelight's `JdbcSqliteDriver` semantics, but connections are kept open in a
 * small pool instead of being closed after every statement and transaction.
 *
 * Why: `JdbcSqliteDriver`'s file-URL connection manager closes the connection when a transaction ends. When the
 * last connection to a WAL database closes, SQLite checkpoints the WAL into the main file and deletes it, so every
 * commit paid a full checkpoint (several fsyncs) instead of one WAL fsync; a till request did 7-9 of those cycles.
 * Keeping idle connections open keeps the WAL alive, and `synchronous=FULL` then costs one fsync per commit.
 *
 * What is kept from `JdbcSqliteDriver`, because [lockForWriting] relies on it:
 * - a transaction pins one connection to its thread for its whole length ([transaction] is thread-local);
 * - transactions are opened and ended with raw `BEGIN` / `END` / `ROLLBACK TRANSACTION`, JDBC autoCommit stays on;
 * - query listeners work as in `JdbcSqliteDriver`.
 * A connection is borrowed for a transaction or for one statement outside a transaction and returned afterwards;
 * an idle connection holds no lock and, in autocommit mode, no read snapshot. [close] closes every connection.
 */
class PooledSqliteDriver(
    private val url: String,
    private val properties: Properties,
) : JdbcDriver() {
    private val idle = ConcurrentLinkedDeque<Connection>()
    private val all: MutableSet<Connection> = Collections.synchronizedSet(mutableSetOf())
    private val transactions = ThreadLocal<Transaction>()
    private val listeners = linkedMapOf<String, MutableSet<Query.Listener>>()

    @Volatile private var closed = false

    override var transaction: Transaction?
        get() = transactions.get()
        set(value) {
            val ending = transactions.get()
            transactions.set(value)
            if (value == null && ending != null) release(ending.connection)
        }

    override fun getConnection(): Connection {
        check(!closed) { "PooledSqliteDriver is closed" }
        return idle.pollFirst() ?: open()
    }

    /** Outside a transaction the statement's connection goes back to the pool; inside one it stays pinned. */
    override fun closeConnection(connection: Connection) {
        if (transaction == null) release(connection)
    }

    override fun Connection.beginTransaction() {
        prepareStatement("BEGIN TRANSACTION").use { it.execute() }
    }

    override fun Connection.endTransaction() {
        prepareStatement("END TRANSACTION").use { it.execute() }
    }

    override fun Connection.rollbackTransaction() {
        prepareStatement("ROLLBACK TRANSACTION").use { it.execute() }
    }

    override fun close() {
        closed = true
        synchronized(all) {
            all.forEach { runCatching { it.close() } }
            all.clear()
        }
        idle.clear()
    }

    override fun addListener(
        vararg queryKeys: String,
        listener: Query.Listener,
    ) {
        synchronized(listeners) { queryKeys.forEach { listeners.getOrPut(it) { linkedSetOf() }.add(listener) } }
    }

    override fun removeListener(
        vararg queryKeys: String,
        listener: Query.Listener,
    ) {
        synchronized(listeners) { queryKeys.forEach { listeners[it]?.remove(listener) } }
    }

    override fun notifyListeners(vararg queryKeys: String) {
        val toNotify = linkedSetOf<Query.Listener>()
        synchronized(listeners) { queryKeys.forEach { listeners[it]?.let(toNotify::addAll) } }
        toNotify.forEach(Query.Listener::queryResultsChanged)
    }

    /** Number of open connections (borrowed and idle); for tests. */
    internal fun openConnections(): Int = all.size

    private fun open(): Connection {
        val connection = DriverManager.getConnection(url, properties)
        all.add(connection)
        if (closed) {
            all.remove(connection)
            connection.close()
            error("PooledSqliteDriver is closed")
        }
        return connection
    }

    private fun release(connection: Connection) {
        if (closed || connection.isClosed) {
            all.remove(connection)
            runCatching { connection.close() }
            return
        }
        idle.offerFirst(connection)
    }
}
