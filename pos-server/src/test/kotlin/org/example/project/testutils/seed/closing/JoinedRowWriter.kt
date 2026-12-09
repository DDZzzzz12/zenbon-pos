package org.example.project.testutils.seed.closing

import app.cash.sqldelight.db.SqlPreparedStatement
import org.example.project.db.DatabaseEngine
import java.math.BigDecimal
import java.util.UUID

/**
 * [org.example.project.testutils.seed.TestRowWriter.insert] for a caller that is already inside a transaction of
 * [engine] on this thread (step 5 S4h): the row is written by the engine's driver on that transaction, so it commits or
 * rolls back with it and a row the transaction wrote (a book it just created) is visible to it. `TestRowWriter` opens a
 * transaction of its own per call, which on Postgres runs on another connection — it cannot see the caller's
 * uncommitted rows, and its row would survive the caller's rollback.
 *
 * Same value types and quoting as `TestRowWriter`; a copy, not an edit, of the shared helper (the parallel-safety rule).
 */
class JoinedRowWriter(
    private val engine: DatabaseEngine,
) {
    /** Inserts one row of [table] in the caller's open transaction; returns its generated id. */
    fun insert(
        table: String,
        vararg values: Pair<String, Any?>,
    ): Long {
        check(engine.transactor.isInTransaction()) { "JoinedRowWriter.insert($table) needs an open transaction on this thread" }
        val written = values.filter { it.second != null }
        val sql = "INSERT INTO ${quote(table)} (${written.joinToString(", ") { quote(it.first) }}) VALUES (${written.joinToString(", ") { "?" }})"
        engine.driver.execute(null, sql, written.size) { written.forEachIndexed { index, (_, value) -> bind(index, value) } }
        return engine.sql.lastInsertId()
    }

    private fun SqlPreparedStatement.bind(
        index: Int,
        value: Any?,
    ) {
        when (value) {
            is String -> bindString(index, value)
            is Long -> bindLong(index, value)
            is Int -> bindLong(index, value.toLong())
            is Boolean -> bindBoolean(index, value)
            is BigDecimal -> bindString(index, value.toPlainString())
            is UUID -> bindString(index, value.toString())
            is Enum<*> -> bindString(index, value.name)
            is kotlinx.datetime.LocalDateTime -> bindString(index, value.toString())
            else -> throw IllegalArgumentException("JoinedRowWriter cannot bind ${value?.let { it::class.qualifiedName }}: $value")
        }
    }

    private companion object {
        private val IDENTIFIER = Regex("[a-z_][a-z0-9_]*")

        fun quote(identifier: String): String {
            require(IDENTIFIER.matches(identifier)) { "not a plain lower-case identifier: $identifier" }
            return "\"$identifier\""
        }
    }
}
