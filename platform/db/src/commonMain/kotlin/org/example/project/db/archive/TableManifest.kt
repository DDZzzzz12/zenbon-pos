package org.example.project.db.archive

import kotlinx.serialization.Serializable

/** One table's entry in an [ArchiveManifest]: its row count and, per DECIMAL column, the sum at the column scale. */
@Serializable
data class TableManifest(
    val rows: Long,
    val totals: Map<String, String>,
)
