package org.example.project.db.archive

/** One archived table: its [columns] in ordinal order and its [primaryKey] columns in key order. */
data class ArchiveTable(
    val name: String,
    val columns: List<ArchiveColumn>,
    val primaryKey: List<String>,
) {
    private val byName: Map<String, ArchiveColumn> = columns.associateBy { it.name }

    fun column(name: String): ArchiveColumn? = byName[name]
}
