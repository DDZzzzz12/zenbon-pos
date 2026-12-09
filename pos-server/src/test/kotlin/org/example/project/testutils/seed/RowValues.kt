package org.example.project.testutils.seed

import java.math.BigDecimal
import java.util.UUID

// Engine-neutral reads of a [TestSql.rows] row. `getObject` answers per driver: Postgres gives `Long`, `Boolean` and
// `BigDecimal`; the SQLite driver gives `Integer` for a small id, `0`/`1` for a boolean column (stored INTEGER) and a
// `String` for a decimal (stored TEXT). A test that runs on both engines reads through these instead of casting.

/** The non-null whole number in [column], as a `Long` on either engine. */
fun Map<String, Any?>.long(column: String): Long = checkNotNull(longOrNull(column)) { "column $column is null" }

/** The whole number in [column] as a `Long`, or null. */
fun Map<String, Any?>.longOrNull(column: String): Long? =
    when (val value = this[column]) {
        null -> null
        is Number -> value.toLong()
        else -> error("column $column is not a number: ${value::class.simpleName} $value")
    }

/** The boolean in [column]: a Postgres `boolean`, or SQLite's `0`/`1`. */
fun Map<String, Any?>.bool(column: String): Boolean =
    when (val value = this[column]) {
        is Boolean -> value
        is Number -> value.toLong() != 0L
        else -> error("column $column is not a boolean: ${value?.let { it::class.simpleName }} $value")
    }

/** The decimal in [column]: a Postgres `numeric`, or SQLite's TEXT spelling of it. */
fun Map<String, Any?>.decimal(column: String): BigDecimal =
    when (val value = this[column]) {
        is BigDecimal -> value
        is String -> BigDecimal(value)
        is Number -> BigDecimal(value.toString())
        else -> error("column $column is not a decimal: ${value?.let { it::class.simpleName }} $value")
    }

/** The boolean in [column], or null. */
fun Map<String, Any?>.boolOrNull(column: String): Boolean? = if (this[column] == null) null else bool(column)

/** The decimal in [column], or null. */
fun Map<String, Any?>.decimalOrNull(column: String): BigDecimal? = if (this[column] == null) null else decimal(column)

/** The uuid in [column], or null: a Postgres `uuid`, or SQLite's TEXT spelling of it. */
fun Map<String, Any?>.uuidOrNull(column: String): UUID? =
    when (val value = this[column]) {
        null -> null
        is UUID -> value
        is String -> UUID.fromString(value)
        else -> error("column $column is not a uuid: ${value::class.simpleName} $value")
    }

/** The non-null uuid in [column]. */

/** The floating-point number in [column] as a `Float`, or null: Postgres `real` gives `Float`, SQLite REAL gives `Double`. */
fun Map<String, Any?>.floatOrNull(column: String): Float? =
    when (val value = this[column]) {
        null -> null
        is Number -> value.toFloat()
        else -> error("column $column is not a number: ${value::class.simpleName} $value")
    }

fun Map<String, Any?>.uuid(column: String): UUID = checkNotNull(uuidOrNull(column)) { "column $column is null" }
