package org.example.project.features.customexport.data.query

/**
 * One `ORDER BY` key, ascending.
 *
 * [nullsLast] spells Postgres's ascending order out as `(column IS NULL), column`, because SQLite
 * sorts NULL first: the same file on both engines.
 */
data class OrderItem(
    val table: String,
    val column: String,
    val nullsLast: Boolean,
)
