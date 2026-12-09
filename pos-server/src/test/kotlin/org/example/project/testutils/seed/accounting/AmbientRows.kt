package org.example.project.testutils.seed.accounting

import app.cash.sqldelight.db.QueryResult
import app.cash.sqldelight.db.SqlPreparedStatement
import app.cash.sqldelight.driver.jdbc.JdbcCursor
import kotlinx.coroutines.runBlocking
import org.example.project.db.DatabaseEngine
import org.example.project.money.Decimal
import java.math.BigDecimal
import java.util.UUID

/**
 * Plain column writes and reads of one table row at a time for the accounting fixtures (step 5 S4i), on the engine's
 * transaction **if one is open on this thread** (inside `AccountingScopeTest.tx` / `TestSeed.write`, where the old
 * fixtures ran inside `transaction {}`), otherwise in a transaction of their own. Writes bind like
 * [org.example.project.testutils.seed.TestRowWriter] (whose private binding this copies), reads return `getObject`
 * values by lower-case column label. Equality conditions only; no joins, no mapping (anti-goal 6) — the typed snapshot
 * is [DbRow].
 */
class AmbientRows(
    private val engine: DatabaseEngine,
) {
    /** Inserts one row of [table] with [values] and returns its generated `id`. */
    fun insert(
        table: String,
        values: List<Pair<String, Any?>>,
    ): Long {
        require(values.isNotEmpty()) { "$table: no columns to insert" }
        val sql =
            "INSERT INTO ${quote(table)} (${values.joinToString(", ") { quote(it.first) }}) " +
                "VALUES (${values.joinToString(", ") { "?" }}) RETURNING id"
        return ambient { query(sql, values.map { it.second }).single().getValue("id").let { (it as Number).toLong() } }
    }

    /** Sets [set] on the row [id] of [table]; returns how many rows changed. */
    fun update(
        table: String,
        id: Long,
        set: List<Pair<String, Any?>>,
    ): Long {
        if (set.isEmpty()) return 0
        val sql = "UPDATE ${quote(table)} SET ${set.joinToString(", ") { "${quote(it.first)} = ?" }} WHERE id = ?"
        return ambient { execute(sql, set.map { it.second } + id) }
    }

    /** Deletes the row [id] of [table]. */
    fun delete(
        table: String,
        id: Long,
    ): Long = ambient { execute("DELETE FROM ${quote(table)} WHERE id = ?", listOf(id)) }

    /** Every row of [table] whose columns equal [where] (all rows when empty), ordered by [orderBy]. */
    fun select(
        table: String,
        where: List<Pair<String, Any?>> = emptyList(),
        orderBy: String = "id",
    ): List<Map<String, Any?>> {
        val condition =
            if (where.isEmpty()) {
                ""
            } else {
                " WHERE " + where.joinToString(" AND ") { (column, value) -> if (value == null) "${quote(column)} IS NULL" else "${quote(column)} = ?" }
            }
        return ambient { query("SELECT * FROM ${quote(table)}$condition ORDER BY ${quote(orderBy)}", where.mapNotNull { it.second }) }
    }

    /** Runs [block] in the open transaction, or in a write transaction of its own when none is open. */
    fun <T> ambient(block: () -> T): T =
        if (engine.transactor.isInTransaction()) block() else runBlocking { engine.transactor.run(write = true, block = block) }

    private fun execute(
        sql: String,
        values: List<Any?>,
    ): Long = engine.driver.execute(null, sql, values.size) { values.forEachIndexed { index, value -> bind(index, value) } }.value

    private fun query(
        sql: String,
        values: List<Any?>,
    ): List<Map<String, Any?>> =
        engine.driver
            .executeQuery(
                null,
                sql,
                { cursor ->
                    val rs = (cursor as JdbcCursor).resultSet
                    val meta = rs.metaData
                    val rows = mutableListOf<Map<String, Any?>>()
                    while (cursor.next().value) {
                        rows += (1..meta.columnCount).associate { meta.getColumnLabel(it).lowercase() to rs.getObject(it) }
                    }
                    QueryResult.Value(rows)
                },
                values.size,
            ) { values.forEachIndexed { index, value -> bind(index, value) } }
            .value

    private fun SqlPreparedStatement.bind(
        index: Int,
        value: Any?,
    ) {
        when (value) {
            null -> bindString(index, null)
            is String -> bindString(index, value)
            is Long -> bindLong(index, value)
            is Int -> bindLong(index, value.toLong())
            is Boolean -> bindBoolean(index, value)
            is BigDecimal -> bindString(index, value.toPlainString())
            is Decimal -> bindString(index, value.toPlainString())
            is UUID -> bindString(index, value.toString())
            is Enum<*> -> bindString(index, value.name)
            is kotlinx.datetime.LocalDateTime -> bindString(index, value.toString())
            is kotlinx.datetime.LocalDate -> bindString(index, value.toString())
            else -> throw IllegalArgumentException("AmbientRows cannot bind ${value::class.qualifiedName}: $value")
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
