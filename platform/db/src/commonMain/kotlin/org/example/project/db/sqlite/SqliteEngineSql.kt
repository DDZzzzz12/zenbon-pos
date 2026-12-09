package org.example.project.db.sqlite

import app.cash.sqldelight.db.QueryResult
import app.cash.sqldelight.db.SqlDriver
import org.example.project.db.EngineSql

/**
 * Engine SQL for SQLite, run through [driver]. SQLite continues an INTEGER PRIMARY KEY after the current
 * maximum id, so there is nothing to resync.
 */
class SqliteEngineSql(
    private val driver: SqlDriver,
) : EngineSql {
    override fun resyncIdSequence(
        table: String,
        idColumn: String,
    ) = Unit

    override fun lastInsertId(): Long =
        driver
            .executeQuery(
                null,
                "SELECT last_insert_rowid()",
                { cursor ->
                    cursor.next()
                    QueryResult.Value(checkNotNull(cursor.getLong(0)) { "last_insert_rowid() returned NULL" })
                },
                0,
            ).value
}
