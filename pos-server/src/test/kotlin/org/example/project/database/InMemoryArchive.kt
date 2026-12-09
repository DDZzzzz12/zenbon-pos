package org.example.project.database

import org.example.project.db.archive.ArchiveManifest
import org.example.project.db.archive.ArchiveSink
import org.example.project.db.archive.ArchiveSource

/** A test archive held in memory: an [ArchiveSink] to write into, then an [ArchiveSource] to restore from. */
class InMemoryArchive : ArchiveSink {
    val csv: MutableMap<String, String> = linkedMapOf()
    var manifest: ArchiveManifest? = null

    override fun table(
        name: String,
        write: ((String) -> Unit) -> Unit,
    ) {
        val sb = StringBuilder()
        write { sb.append(it) }
        csv[name] = sb.toString()
    }

    fun source(
        manifest: ArchiveManifest? = this.manifest,
        csv: Map<String, String> = this.csv,
    ): ArchiveSource =
        object : ArchiveSource {
            override val manifest: ArchiveManifest? = manifest
            override val schemaVersion: Int? = manifest?.schemaVersion
            override val tables: Set<String> = csv.keys

            override fun read(table: String): CharIterator = csv.getValue(table).iterator()
        }
}
