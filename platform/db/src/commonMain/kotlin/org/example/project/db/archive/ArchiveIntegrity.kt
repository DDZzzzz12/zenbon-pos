package org.example.project.db.archive

/**
 * Checks an archive against its own manifest before anything is loaded, on either engine and at any schema
 * version: the manifest and the data files name the same tables, and each file's row count and decimal totals
 * equal its manifest entry. The decimal columns and their scales come from the manifest itself, so no schema is
 * needed to judge an archive of another version.
 */
object ArchiveIntegrity {
    fun verify(
        source: ArchiveSource,
        manifest: ArchiveManifest,
    ) {
        (manifest.tables.keys - source.tables).firstOrNull()?.let { throw ArchiveRefusal.Damaged(it, "is listed in the manifest but has no data file") }
        (source.tables - manifest.tables.keys).firstOrNull()?.let { throw ArchiveRefusal.Damaged(it, "has a data file the manifest does not list") }
        manifest.tables.entries.sortedBy { it.key }.forEach { (name, expected) ->
            val actual = ManifestTally.of(shapeOf(name, expected), source.read(name))
            if (actual != expected) {
                throw ArchiveRefusal.Damaged(
                    name,
                    "holds ${actual.rows} rows (totals ${actual.totals}), its manifest says ${expected.rows} (totals ${expected.totals})",
                )
            }
        }
    }

    /** The table as far as a tally needs it: its decimal columns, each at the scale its manifest total is written in. */
    fun shapeOf(
        name: String,
        entry: TableManifest,
    ): ArchiveTable =
        ArchiveTable(
            name = name,
            columns = entry.totals.map { (column, total) -> ArchiveColumn(column, ColumnFamily.DECIMAL, total.substringAfter('.', "").length) },
            primaryKey = emptyList(),
        )
}
