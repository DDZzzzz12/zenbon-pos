package org.example.project.db.archive

import kotlinx.serialization.Serializable

/**
 * What an archive says about itself (spec §7): the shared [schemaVersion], the [engine] that wrote it
 * (`POSTGRES`/`SQLITE`, informational) and every table's row count and decimal totals. A restore refuses another
 * schema version and rolls back when the loaded data does not match.
 */
@Serializable
data class ArchiveManifest(
    val schemaVersion: Int,
    val engine: String,
    val tables: Map<String, TableManifest>,
)
