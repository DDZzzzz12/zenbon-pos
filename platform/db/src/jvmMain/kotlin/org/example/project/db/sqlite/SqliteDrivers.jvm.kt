package org.example.project.db.sqlite

import app.cash.sqldelight.db.SqlDriver
import java.sql.DriverManager
import java.util.Properties

/**
 * Opens the JDBC SQLite driver the way the server uses it. Every connection gets WAL (readers do not
 * block the writer), `synchronous=FULL`, enforced foreign keys (off by default in SQLite) and a busy
 * timeout, which is what a `BEGIN IMMEDIATE` waits on while another connection holds the write lock, and a
 * Unicode-aware `lower()` ([UnicodeLowerFunction]) replacing SQLite's ASCII-only built-in. Connections are pooled
 * and kept open ([PooledSqliteDriver]), so the WAL is not checkpointed and deleted after every commit.
 */
object SqliteDrivers {
    private const val BUSY_TIMEOUT_MILLIS = "5000"

    init {
        DriverManager.registerDriver(UnicodeSqliteJdbcDriver())
    }

    /**
     * [path] must be a file: an in-memory URL makes the driver share one connection across threads.
     *
     * [foreignKeys] `false` is only for [SqliteMigrationChain.migrate]: SQLite's `DROP TABLE` runs an implicit
     * `DELETE` that fires `ON DELETE CASCADE` / `SET NULL` even with deferred foreign keys, and
     * `PRAGMA foreign_keys` is a no-op inside a transaction, so a table rebuild is only safe on a connection
     * that was opened with enforcement off. Never use it for the driver the server runs on.
     */
    fun openFile(
        path: String,
        foreignKeys: Boolean = true,
    ): SqlDriver {
        val properties =
            Properties().apply {
                setProperty("foreign_keys", foreignKeys.toString())
                setProperty("journal_mode", "WAL")
                setProperty("synchronous", "FULL")
                setProperty("busy_timeout", BUSY_TIMEOUT_MILLIS)
            }
        return PooledSqliteDriver("${UnicodeSqliteJdbcDriver.PREFIX}$path", properties)
    }
}
