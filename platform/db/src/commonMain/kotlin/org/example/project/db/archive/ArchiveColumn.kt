package org.example.project.db.archive

/** One archived column; [scale] is set exactly for [ColumnFamily.DECIMAL]. */
data class ArchiveColumn(
    val name: String,
    val family: ColumnFamily,
    val scale: Int? = null,
) {
    init {
        require((family == ColumnFamily.DECIMAL) == (scale != null)) { "$name: a scale is set exactly for DECIMAL, got $family/$scale" }
    }
}
