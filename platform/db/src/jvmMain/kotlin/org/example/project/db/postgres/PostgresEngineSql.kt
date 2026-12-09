package org.example.project.db.postgres

import app.cash.sqldelight.db.QueryResult
import app.cash.sqldelight.db.SqlDriver
import org.example.project.db.EngineSql

/**
 * Engine SQL for PostgreSQL, run through [driver].
 *
 * [resyncIdSequence] only ever raises a serial/identity sequence: the target is the larger of the
 * column's maximum and the sequence's own last value, so ids handed out to rows since deleted, or to
 * another transaction that has not committed yet, are never handed out again. An empty table whose
 * sequence was never used is left so the next generated id is 1.
 */
class PostgresEngineSql(
    private val driver: SqlDriver,
) : EngineSql {
    override fun resyncIdSequence(
        table: String,
        idColumn: String,
    ) {
        require(IDENTIFIER.matches(table)) { "Invalid table name: $table" }
        require(IDENTIFIER.matches(idColumn)) { "Invalid column name: $idColumn" }
        val sequence =
            checkNotNull(serialSequence(table, idColumn)) { "$table.$idColumn has no serial or identity sequence to resync" }
        raise(sequence, table, idColumn)
    }

    /** `lastval()`: the value the last `nextval` of this session returned, i.e. the serial id just generated. */
    override fun lastInsertId(): Long =
        driver
            .executeQuery(
                null,
                "SELECT lastval()",
                { cursor ->
                    cursor.next()
                    QueryResult.Value(checkNotNull(cursor.getLong(0)) { "lastval() returned NULL" })
                },
                0,
            ).value

    private fun serialSequence(
        table: String,
        idColumn: String,
    ): String? =
        driver
            .executeQuery(
                null,
                "SELECT pg_get_serial_sequence(?, ?)",
                { cursor ->
                    cursor.next()
                    QueryResult.Value(cursor.getString(0))
                },
                2,
            ) {
                bindString(0, table)
                bindString(1, idColumn)
            }.value

    /**
     * `setval(seq, target, true)` makes the next id `target + 1`; a target of 0 (empty table, unused
     * sequence) becomes `setval(seq, 1, false)`, whose next id is 1 — a sequence's minimum is 1.
     */
    private fun raise(
        sequence: String,
        table: String,
        idColumn: String,
    ) {
        driver
            .executeQuery(
                null,
                "SELECT setval(CAST(? AS regclass), GREATEST(target, 1), target > 0) FROM (" +
                    "SELECT GREATEST(" +
                    "COALESCE((SELECT MAX($idColumn) FROM $table), 0), " +
                    "COALESCE(pg_sequence_last_value(CAST(? AS regclass)), 0)" +
                    ") AS target) AS resync",
                { QueryResult.Unit },
                2,
            ) {
                bindString(0, sequence)
                bindString(1, sequence)
            }.value
    }

    private companion object {
        val IDENTIFIER = Regex("^[a-z_][a-z0-9_]*$")
    }
}
