package org.example.project.testutils.seed

import app.cash.sqldelight.db.SqlPreparedStatement
import kotlinx.coroutines.runBlocking
import org.example.project.db.DatabaseEngine
import org.example.project.db.EngineKind
import org.example.project.db.adapters.InstantTextAdapter
import org.example.project.db.adapters.LocalDateTextAdapter
import org.example.project.db.adapters.LocalDateTimeTextAdapter
import org.example.project.money.Decimal
import java.math.BigDecimal
import java.util.UUID

/**
 * The step-5 test row builder (decision D4): writes a row no repository can write — a fiscal fixture with a chosen
 * client id, a historic shape, a state the services refuse to produce (a lost queue row, a dead worker's lease). Named
 * columns with typed values, sent as SQLDelight driver statements on [engine], each call in its own write transaction
 * of the engine's transactor. Not a query layer (anti-goal 6): it reads nothing back but a generated id, and it has no
 * joins, conditions beyond column equality, or mapping.
 *
 * A value is a `String`, `Long`, `Int`, `Boolean`, `BigDecimal`, [Decimal], `UUID`, an enum (written as its name),
 * a `kotlinx.datetime` `LocalDateTime`/`LocalDate` or `kotlin.time.Instant` (ISO text; on SQLite the engine's column-adapter text) or null; anything else is refused before the statement
 * runs. Non-text values are bound as text where the column type differs (the TestDb pool runs with
 * `stringtype=unspecified`, so Postgres casts them to the column's type).
 */
class TestRowWriter(
    private val engine: DatabaseEngine,
) {
    /**
     * Inserts one row of [table] and returns its generated id (`lastInsertId`, read in the same transaction). Only for a
     * table whose key the database generates and an insert that does not supply it: otherwise `lastval()` answers a
     * sequence value an earlier statement left on the connection.
     */
    fun insert(
        table: String,
        vararg values: Pair<String, Any?>,
    ): Long {
        require(values.isNotEmpty()) { "$table: no columns to insert" }
        val sql = "INSERT INTO ${quote(table)} (${values.joinToString(", ") { quote(it.first) }}) VALUES (${values.joinToString(", ") { "?" }})"
        return write {
            execute(sql, values.map { it.second })
            engine.sql.lastInsertId()
        }
    }

    /** Sets [set] on every row of [table] whose columns equal [where]; returns how many rows changed. */
    fun update(
        table: String,
        set: Map<String, Any?>,
        where: Map<String, Any?>,
    ): Long {
        require(set.isNotEmpty()) { "$table: nothing to set" }
        require(where.isNotEmpty()) { "$table: an update needs a condition" }
        val sql = "UPDATE ${quote(table)} SET ${set.keys.joinToString(", ") { "${quote(it)} = ?" }} WHERE ${condition(where)}"
        return write { execute(sql, set.values + where.values.filterNotNull()) }
    }

    /** Deletes every row of [table] whose columns equal [where]; returns how many rows went. */
    fun delete(
        table: String,
        where: Map<String, Any?>,
    ): Long {
        require(where.isNotEmpty()) { "$table: a delete needs a condition" }
        // A null condition is written `IS NULL` and binds nothing.
        return write { execute("DELETE FROM ${quote(table)} WHERE ${condition(where)}", where.values.filterNotNull()) }
    }

    /** SQLite stores timestamps and dates as the text its column adapters write; Postgres casts ISO text. */
    private val sqlite: Boolean get() = engine.kind == EngineKind.SQLITE

    private fun <T> write(block: () -> T): T = runBlocking { engine.transactor.run(write = true, block = block) }

    private fun execute(
        sql: String,
        values: Collection<Any?>,
    ): Long {
        val bound = values.toList()
        return engine.driver.execute(null, sql, bound.size) { bound.forEachIndexed { index, value -> bind(index, value) } }.value
    }

    private fun condition(where: Map<String, Any?>): String =
        where.entries.joinToString(" AND ") { (column, value) -> if (value == null) "${quote(column)} IS NULL" else "${quote(column)} = ?" }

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
            is kotlinx.datetime.LocalDateTime -> bindString(index, if (sqlite) LocalDateTimeTextAdapter.encode(value) else value.toString())
            is kotlinx.datetime.LocalDate -> bindString(index, if (sqlite) LocalDateTextAdapter.encode(value) else value.toString())
            is kotlin.time.Instant -> bindString(index, if (sqlite) InstantTextAdapter.encode(value) else value.toString())
            else -> throw IllegalArgumentException("TestRowWriter cannot bind ${value::class.qualifiedName}: $value")
        }
    }

    private companion object {
        private val IDENTIFIER = Regex("[a-z_][a-z0-9_]*")

        /** Quoted always, so a reserved word (`role`, `name`, `timestamp`) needs no special case; lower-case names only. */
        fun quote(identifier: String): String {
            require(IDENTIFIER.matches(identifier)) { "not a plain lower-case identifier: $identifier" }
            return "\"$identifier\""
        }
    }
}
