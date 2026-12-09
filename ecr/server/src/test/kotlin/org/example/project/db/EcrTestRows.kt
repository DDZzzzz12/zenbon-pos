package org.example.project.db

import app.cash.sqldelight.db.QueryResult
import app.cash.sqldelight.db.SqlDriver

/**
 * Raw-SQL reads for the contracts' Z-Bon stamp cases, the same SQL on SQLite and PostgreSQL: a row's columns as text,
 * so a case can show that a stamp wrote `zbon_id` and nothing else. Run them inside a transaction of the engine that
 * owns [SqlDriver].
 */
object EcrTestRows {
    /** The [columns] of [table]'s row whose [idColumn] is [id], each as text, in the given order. */
    fun columns(
        driver: SqlDriver,
        table: String,
        idColumn: String,
        id: Long,
        columns: List<String>,
    ): List<String?> =
        driver
            .executeQuery(
                null,
                "SELECT ${columns.joinToString()} FROM $table WHERE $idColumn = ?",
                { cursor ->
                    check(cursor.next().value) { "$table row $id is missing" }
                    QueryResult.Value(columns.indices.map { cursor.getString(it) })
                },
                1,
            ) { bindLong(0, id) }
            .value

    /** The `zbon_id` of [table]'s row whose [idColumn] is [id]. */
    fun zBonId(
        driver: SqlDriver,
        table: String,
        idColumn: String,
        id: Long,
    ): Long? =
        driver
            .executeQuery(
                null,
                "SELECT zbon_id FROM $table WHERE $idColumn = ?",
                { cursor ->
                    check(cursor.next().value) { "$table row $id is missing" }
                    QueryResult.Value(cursor.getLong(0))
                },
                1,
            ) { bindLong(0, id) }
            .value

    /** How many rows of [table] carry `zbon_id` = [zBonId]. */
    fun countInZBon(
        driver: SqlDriver,
        table: String,
        zBonId: Long,
    ): Long =
        driver
            .executeQuery(
                null,
                "SELECT COUNT(*) FROM $table WHERE zbon_id = ?",
                { cursor ->
                    cursor.next()
                    QueryResult.Value(requireNotNull(cursor.getLong(0)))
                },
                1,
            ) { bindLong(0, zBonId) }
            .value
}
