package org.example.project.testutils.seed.closing

import org.example.project.testutils.seed.TestSql

/**
 * `testutils.LegacyTableDump` on a TestDb database (step 5 S4h): a table's rows as text for the fiscal row goldens and
 * characterisations — a header line of the column names, then one `|`-separated line per row in [dump]'s order, each
 * value as `ResultSet.getString` (a decimal keeps the scale the database holds), NULL written as `∅` (a stored `∅`
 * fails the dump), and inside a value a backslash, `|`, CR and LF escaped. Same text as the H2 dump; read with plain
 * JDBC through [TestSql] instead of the Exposed connection. Identifiers are quoted, so a reserved word (`state`) works.
 */
class TableDump(
    private val sql: TestSql,
) {
    fun dump(
        table: String,
        columns: List<String>,
        orderBy: String,
        /** Rewrites one non-NULL value before it is escaped; gets the whole row by column name. */
        cell: (column: String, value: String, row: Map<String, String?>) -> String = { _, value, _ -> value },
    ): String {
        require(columns.isNotEmpty()) { "no columns to dump for $table" }
        val lines = mutableListOf(columns.joinToString("|"))
        val query = "SELECT ${columns.joinToString(", ") { quote(it) }} FROM ${quote(table)} ORDER BY ${quote(orderBy)}"
        sql.query(query, emptyArray()) { rs ->
            while (rs.next()) {
                val row = columns.indices.associate { i -> columns[i] to rs.getString(i + 1) }
                row.forEach { (column, value) ->
                    check(value != NULL) { "$table.$column holds the NULL sentinel $NULL as a value; the dump would read it as NULL" }
                }
                lines += columns.joinToString("|") { column -> row[column]?.let { escape(cell(column, it, row)) } ?: NULL }
            }
        }
        return lines.joinToString("\n", postfix = "\n")
    }

    private fun quote(identifier: String): String = "\"$identifier\""

    private fun escape(value: String): String =
        value
            .replace("\\", "\\\\")
            .replace("|", "\\|")
            .replace("\r", "\\r")
            .replace("\n", "\\n")

    private companion object {
        const val NULL = "∅"
    }
}
