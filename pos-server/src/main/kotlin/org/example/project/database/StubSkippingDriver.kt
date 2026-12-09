package org.example.project.database

import app.cash.sqldelight.db.QueryResult
import app.cash.sqldelight.db.SqlDriver
import app.cash.sqldelight.db.SqlPreparedStatement

/**
 * Runs an area's generated `Schema.create` while dropping the `CREATE TABLE` and `CREATE INDEX` statements on
 * [stubs]: tables another area owns, which the area's SQLite schema declares only so its own queries compile.
 * Every other call goes to [delegate] unchanged.
 */
class StubSkippingDriver(
    private val delegate: SqlDriver,
    private val stubs: Set<String>,
) : SqlDriver by delegate {
    override fun execute(
        identifier: Int?,
        sql: String,
        parameters: Int,
        binders: (SqlPreparedStatement.() -> Unit)?,
    ): QueryResult<Long> = if (targetsStub(sql)) QueryResult.Value(0L) else delegate.execute(identifier, sql, parameters, binders)

    private fun targetsStub(sql: String): Boolean {
        val table = CREATE_TABLE.find(sql)?.groupValues?.get(1) ?: CREATE_INDEX.find(sql)?.groupValues?.get(1) ?: return false
        return table.lowercase() in stubs
    }

    private companion object {
        val CREATE_TABLE = Regex("""^\s*CREATE\s+TABLE\s+(?:IF\s+NOT\s+EXISTS\s+)?["`]?(\w+)""", RegexOption.IGNORE_CASE)
        val CREATE_INDEX =
            Regex("""^\s*CREATE\s+(?:UNIQUE\s+)?INDEX\s+(?:IF\s+NOT\s+EXISTS\s+)?\S+\s+ON\s+["`]?(\w+)""", RegexOption.IGNORE_CASE)
    }
}
