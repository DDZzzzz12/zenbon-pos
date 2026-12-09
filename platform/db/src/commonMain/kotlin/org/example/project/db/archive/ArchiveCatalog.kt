package org.example.project.db.archive

/**
 * Every table an archive may carry, with each column's family and scale: what a SQLite file cannot tell from its
 * declared types (a decimal, a timestamp and a boolean are all TEXT or INTEGER there). Kept as
 * `db/archive-columns.tsv`, checked against a fresh Postgres install.
 */
class ArchiveCatalog(
    val tables: Map<String, ArchiveTable>,
) {
    fun table(name: String): ArchiveTable? = tables[name]
}
