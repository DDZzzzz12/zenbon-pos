package org.example.project.testutils.seed

/**
 * A BOOLEAN read back through `getObject`, whatever the engine answered: PostgreSQL gives a `Boolean`, SQLite (which
 * stores the flag as `INTEGER` 0/1) gives a number. For tests that read raw rows ([TestSql.rows]) on either engine.
 */
fun Any?.asDbBoolean(): Boolean =
    when (this) {
        is Boolean -> this
        is Number -> toLong() != 0L
        else -> throw IllegalArgumentException("not a database boolean: $this")
    }
