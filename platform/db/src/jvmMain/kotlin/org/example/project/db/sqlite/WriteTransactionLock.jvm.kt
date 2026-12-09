package org.example.project.db.sqlite

import app.cash.sqldelight.db.SqlDriver

/**
 * Swaps the deferred transaction the driver just opened for an immediate one on the same
 * connection; the driver's own `END`/`ROLLBACK TRANSACTION` then closes it. If the lock cannot be had
 * within the busy timeout, a deferred transaction is reopened so the driver's rollback still finds
 * one, and the failure propagates.
 *
 * Relies on [PooledSqliteDriver] (the concurrency contract tests fail loudly if this stops holding): it pins
 * one connection to the thread for the whole transaction and opens/ends transactions with raw
 * `BEGIN TRANSACTION` / `END TRANSACTION` / `ROLLBACK TRANSACTION`, leaving JDBC autoCommit on — the semantics
 * of SQLDelight's `JdbcSqliteDriver`, which it replaces. Other JDBC drivers (`DataSource.asJdbcDriver()` toggles
 * autoCommit; an in-memory URL shares one connection across threads) break those assumptions, hence the type check.
 *
 * Refuses a [nested] transaction: its `COMMIT` would silently commit the outer transaction's work.
 */
internal actual fun SqlDriver.lockForWriting(nested: Boolean) {
    check(this is PooledSqliteDriver) { "SqliteTransactor needs a PooledSqliteDriver on the JVM, got ${this::class.qualifiedName}" }
    check(!nested) { "A write transaction cannot be nested in another transaction on the same thread" }
    execute(null, "COMMIT", 0)
    try {
        execute(null, "BEGIN IMMEDIATE", 0)
    } catch (e: Exception) {
        execute(null, "BEGIN", 0)
        throw e
    }
}
