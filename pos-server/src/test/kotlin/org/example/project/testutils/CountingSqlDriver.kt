package org.example.project.testutils

import app.cash.sqldelight.db.QueryResult
import app.cash.sqldelight.db.SqlCursor
import app.cash.sqldelight.db.SqlDriver
import app.cash.sqldelight.db.SqlPreparedStatement
import java.util.concurrent.CopyOnWriteArrayList

/**
 * A [SqlDriver] that records the SQL of every statement SQLDelight runs through it, then delegates.
 *
 * A query-count test wraps the engine's driver (`CountingSqlDriver(db.engine.driver)`) and builds the
 * repositories under test on it.
 */
class CountingSqlDriver(
    private val delegate: SqlDriver,
) : SqlDriver by delegate {
    /** The SQL of every statement run since the last [clear], in order. */
    val captured: MutableList<String> = CopyOnWriteArrayList()

    fun clear() = captured.clear()

    override fun <R> executeQuery(
        identifier: Int?,
        sql: String,
        mapper: (SqlCursor) -> QueryResult<R>,
        parameters: Int,
        binders: (SqlPreparedStatement.() -> Unit)?,
    ): QueryResult<R> {
        captured += sql
        return delegate.executeQuery(identifier, sql, mapper, parameters, binders)
    }

    override fun execute(
        identifier: Int?,
        sql: String,
        parameters: Int,
        binders: (SqlPreparedStatement.() -> Unit)?,
    ): QueryResult<Long> {
        captured += sql
        return delegate.execute(identifier, sql, parameters, binders)
    }
}
