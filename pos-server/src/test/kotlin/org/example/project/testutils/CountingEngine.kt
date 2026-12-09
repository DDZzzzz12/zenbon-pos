package org.example.project.testutils

import app.cash.sqldelight.db.QueryResult
import app.cash.sqldelight.db.SqlCursor
import app.cash.sqldelight.db.SqlDriver
import app.cash.sqldelight.db.SqlPreparedStatement
import org.example.project.db.DatabaseEngine
import java.util.concurrent.atomic.AtomicInteger

/**
 * [engine] with a driver that counts every query it runs into [count]. A repository over the engine runs its
 * SQL on the engine's raw JDBC, which [QueryCounter] (an Exposed statement interceptor) never sees; this sees it.
 */
fun countingEngine(
    engine: DatabaseEngine,
    count: AtomicInteger,
): DatabaseEngine {
    val real = engine.driver
    val driver =
        object : SqlDriver by real {
            override fun <R> executeQuery(
                identifier: Int?,
                sql: String,
                mapper: (SqlCursor) -> QueryResult<R>,
                parameters: Int,
                binders: (SqlPreparedStatement.() -> Unit)?,
            ): QueryResult<R> {
                count.incrementAndGet()
                return real.executeQuery(identifier, sql, mapper, parameters, binders)
            }
        }
    return object : DatabaseEngine by engine {
        override val driver: SqlDriver = driver
    }
}
