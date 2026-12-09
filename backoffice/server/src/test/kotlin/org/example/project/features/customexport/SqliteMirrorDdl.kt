package org.example.project.features.customexport

import org.example.project.db.testing.TableShape

/**
 * SQLite `CREATE TABLE` statements mirroring a PostgreSQL [SchemaSnapshot][org.example.project.db.testing.SchemaSnapshot]
 * (Decision 10). The tables the export reads belong to other areas, whose SQLite schemas do not exist yet,
 * so the SQLite leg of [ExportRunnerContract] stores them by the framework's storage conventions instead:
 *
 * - **TEXT** for text, decimal, timestamp, timestamptz, date, uuid and json — decimals as their plain
 *   string, timestamps as `LocalDateTimeTextAdapter` text, dates as ISO `yyyy-MM-dd`;
 * - **INTEGER** for integer and boolean (0/1); **BLOB** for binary;
 * - nullability and single- or multi-column unique sets as the snapshot reports them;
 * - the primary key from [primaryKeys] (the snapshot does not carry it), so an `INTEGER` key is SQLite's
 *   rowid alias as on a real schema;
 * - **no** foreign keys and **no** defaults: fixture rows give every NOT NULL value themselves, on both
 *   legs, so neither can make the two databases hold different rows.
 *
 * Every identifier is quoted; SQLite folds neither case, so a quoted name matches the renderer's
 * unquoted one.
 */
object SqliteMirrorDdl {
    fun statements(
        tables: List<TableShape>,
        primaryKeys: Map<String, String>,
    ): List<String> = tables.map { createTable(it, primaryKeys[it.name]) }

    private fun createTable(
        table: TableShape,
        primaryKey: String?,
    ): String {
        require(primaryKey == null || table.columns.any { it.name == primaryKey }) { "${table.name} has no column $primaryKey" }
        val columns =
            table.columns.map { column ->
                buildString {
                    append(quote(column.name)).append(' ').append(sqliteType(column.family))
                    if (column.name == primaryKey) append(" PRIMARY KEY")
                    if (!column.nullable) append(" NOT NULL")
                }
            }
        val uniques =
            table.uniqueColumnSets
                .map { set -> set.sorted() }
                .sortedBy { it.joinToString() }
                .map { set -> "UNIQUE (${set.joinToString(", ") { quote(it) }})" }
        return "CREATE TABLE ${quote(table.name)} (${(columns + uniques).joinToString(", ")})"
    }

    private fun sqliteType(family: String): String =
        when (family) {
            "integer", "boolean" -> "INTEGER"
            "binary" -> "BLOB"
            "text", "decimal", "timestamp", "timestamptz", "date", "uuid", "json" -> "TEXT"
            else -> error("No SQLite storage convention for the column family '$family'")
        }

    private fun quote(name: String): String = "\"$name\""
}
