package org.example.project.features.backup.data.service

import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import org.example.project.db.archive.ArchiveManifest
import org.example.project.db.archive.ArchiveSource

/**
 * A backup ZIP as read by [ArchiveZip]: `metadata.json`, the manifest inside it (null before step 3), the table
 * CSVs and the document files. The schema version is the manifest's, else the `flywayVersion` every archive since
 * 1.0 carries; `unknown` or unreadable is null.
 */
class ReadArchive(
    val metadata: JsonObject,
    override val manifest: ArchiveManifest?,
    val csv: Map<String, ByteArray>,
    val files: Map<String, ByteArray>,
) : ArchiveSource {
    override val schemaVersion: Int? =
        manifest?.schemaVersion?.takeIf { it > 0 }
            ?: (metadata["flywayVersion"] as? JsonPrimitive)?.contentOrNull?.substringBefore('.')?.toIntOrNull()

    override val tables: Set<String> get() = csv.keys

    override fun read(table: String): CharIterator = csv.getValue(table).decodeToString().iterator()

    /** The document storage root of the installation that wrote the archive. */
    val documentStoragePath: String? get() = (metadata["documentStoragePath"] as? JsonPrimitive)?.contentOrNull

    val backupDate: String get() = (metadata["backupDate"] as? JsonPrimitive)?.contentOrNull ?: "unknown"
}
