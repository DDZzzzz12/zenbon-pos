package org.example.project.features.employee

import app.cash.sqldelight.db.QueryResult
import app.cash.sqldelight.db.SqlCursor
import app.cash.sqldelight.db.SqlDriver
import app.cash.sqldelight.db.SqlPreparedStatement
import org.example.project.db.DatabaseEngine

/**
 * A [DatabaseEngine] that runs a hook right after the next query, on the same connection: it stands in
 * for another writer committing between a repository's read and its write. Under READ_COMMITTED that
 * interleaving is real (a second admin's edit lands while the first one's transaction is open); running
 * the hook on the same connection makes it deterministic on every engine.
 */
class InterleavingEngine(
    private val delegate: DatabaseEngine,
) : DatabaseEngine by delegate {
    private var pending: (() -> Unit)? = null

    /** Arms [hook] to run once, directly after the next query this engine's driver executes. */
    fun afterNextQuery(hook: () -> Unit) {
        pending = hook
    }

    override val driver: SqlDriver =
        object : SqlDriver by delegate.driver {
            override fun <R> executeQuery(
                identifier: Int?,
                sql: String,
                mapper: (SqlCursor) -> QueryResult<R>,
                parameters: Int,
                binders: (SqlPreparedStatement.() -> Unit)?,
            ): QueryResult<R> {
                val result = delegate.driver.executeQuery(identifier, sql, mapper, parameters, binders)
                pending?.let { hook ->
                    pending = null
                    hook()
                }
                return result
            }
        }
}
