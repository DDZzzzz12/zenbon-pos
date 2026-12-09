package org.example.project.db.archive

/**
 * The text form of an [ArchiveCatalog]: one line per column, `table<TAB>column<TAB>family<TAB>scale<TAB>pkOrdinal`,
 * tables sorted by name and columns in ordinal order; an empty scale or pkOrdinal means none. `#` starts a comment.
 */
object ArchiveCatalogTsv {
    private const val FIELDS = 5

    fun parse(text: String): ArchiveCatalog {
        val rows =
            text
                .lineSequence()
                .filter { it.isNotBlank() && !it.startsWith("#") }
                .map { line ->
                    val f = line.split('\t')
                    require(f.size == FIELDS) { "archive catalog line needs $FIELDS fields: $line" }
                    Row(f[0], ArchiveColumn(f[1], ColumnFamily.valueOf(f[2]), f[3].ifEmpty { null }?.toInt()), f[4].ifEmpty { null }?.toInt())
                }.toList()
        val tables =
            rows.groupBy { it.table }.mapValues { (table, cols) ->
                ArchiveTable(
                    name = table,
                    columns = cols.map { it.column },
                    primaryKey = cols.filter { it.pkOrdinal != null }.sortedBy { it.pkOrdinal }.map { it.column.name },
                )
            }
        return ArchiveCatalog(tables)
    }

    fun print(catalog: ArchiveCatalog): String =
        buildString {
            catalog.tables.values.sortedBy { it.name }.forEach { table ->
                table.columns.forEach { col ->
                    val pk =
                        table.primaryKey
                            .indexOf(col.name)
                            .takeIf { it >= 0 }
                            ?.plus(1)
                    append(table.name)
                        .append('\t')
                        .append(col.name)
                        .append('\t')
                        .append(col.family.name)
                        .append('\t')
                    append(col.scale?.toString().orEmpty()).append('\t').append(pk?.toString().orEmpty()).append('\n')
                }
            }
        }

    private data class Row(
        val table: String,
        val column: ArchiveColumn,
        val pkOrdinal: Int?,
    )
}
