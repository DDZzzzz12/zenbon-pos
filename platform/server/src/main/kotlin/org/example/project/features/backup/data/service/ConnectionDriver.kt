package org.example.project.features.backup.data.service

import app.cash.sqldelight.Query
import app.cash.sqldelight.Transacter
import app.cash.sqldelight.db.QueryResult
import app.cash.sqldelight.driver.jdbc.JdbcDriver
import java.sql.Connection

/**
 * A SQLDelight driver over one borrowed JDBC [connection]: every statement runs on it, inside whatever transaction
 * its owner has open. The owner commits, rolls back and closes it; [newTransaction] is refused so nothing here can
 * commit behind the owner's back. Lets the restore's in-transaction steps run the same `SqlDriver` code on the
 * Postgres restore connection as on SQLite.
 */
class ConnectionDriver(
    private val connection: Connection,
) : JdbcDriver() {
    override fun getConnection(): Connection = connection

    override fun closeConnection(connection: Connection) = Unit

    override fun newTransaction(): QueryResult<Transacter.Transaction> = throw UnsupportedOperationException("the connection's owner holds the transaction")

    override fun addListener(
        vararg queryKeys: String,
        listener: Query.Listener,
    ) = Unit

    override fun removeListener(
        vararg queryKeys: String,
        listener: Query.Listener,
    ) = Unit

    override fun notifyListeners(vararg queryKeys: String) = Unit
}
