package org.example.project.features.fiscalgolden

import org.example.project.testutils.seed.DumpSpelling
import org.example.project.testutils.seed.TestSql
import java.sql.Types

/**
 * A table's rows as text, for the fiscal row goldens: a header line of the column names, then one
 * `|`-separated line per row in [dump]'s order.
 *
 * Read with plain JDBC over the scenario's test database ([TestSql]), identifiers quoted, each value as
 * `ResultSet.getString` so a decimal keeps the scale the database holds (`25.0000`, not `25`), except a
 * BOOLEAN column, which is written `TRUE`/`FALSE` whatever spelling the driver gives it (the goldens were
 * recorded on H2, whose `getString` answers that; Postgres answers `t`/`f`). On SQLite, which stores booleans as 0/1 and
 * timestamps as fixed-width `T` text, [DumpSpelling] spells both the way Postgres `getString` does. NULL is written as `∅`; a stored
 * value equal to `∅` fails the dump, so the sentinel can never be ambiguous. Inside a value a backslash,
 * `|`, CR and LF are escaped (`\\`, `\|`, `\r`, `\n`) so one row is always one line.
 */
object TableDump {
    private const val NULL = "∅"

    fun dump(
        sql: TestSql,
        table: String,
        columns: List<String>,
        orderBy: String,
        /** Rewrites one non-NULL value before it is escaped; gets the whole row by column name. */
        cell: (column: String, value: String, row: Map<String, String?>) -> String = { _, value, _ -> value },
    ): String {
        require(columns.isNotEmpty()) { "no columns to dump for $table" }
        val lines = mutableListOf(columns.joinToString("|"))
        val select = "SELECT ${columns.joinToString(", ") { quote(it) }} FROM ${quote(table)} ORDER BY ${quote(orderBy)}"
        sql.query(select, emptyArray()) { rs ->
            val booleans = columns.indices.filter { rs.metaData.getColumnType(it + 1).let { type -> type == Types.BOOLEAN || type == Types.BIT } }.toSet()
            while (rs.next()) {
                val row =
                    columns.indices.associate { i ->
                        columns[i] to if (i in booleans) booleanText(rs, i + 1) else DumpSpelling.spell(sql.engineKind, table, columns[i], rs.getString(i + 1))
                    }
                row.forEach { (column, value) ->
                    check(value != NULL) { "$table.$column holds the NULL sentinel $NULL as a value; the dump would read it as NULL" }
                }
                lines += columns.joinToString("|") { column -> row[column]?.let { escape(cell(column, it, row)) } ?: NULL }
            }
        }
        return lines.joinToString("\n", postfix = "\n")
    }

    /** A BOOLEAN as H2's `getString` spelled it (`TRUE`/`FALSE`), whatever the driver answers; null for NULL. */
    private fun booleanText(
        rs: java.sql.ResultSet,
        index: Int,
    ): String? {
        val value = rs.getBoolean(index)
        return if (rs.wasNull()) {
            null
        } else if (value) {
            "TRUE"
        } else {
            "FALSE"
        }
    }

    private fun quote(identifier: String): String = "\"$identifier\""

    private fun escape(value: String): String =
        value
            .replace("\\", "\\\\")
            .replace("|", "\\|")
            .replace("\r", "\\r")
            .replace("\n", "\\n")
}
