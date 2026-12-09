package org.example.project.db.archive

/** An archive being restored: its [manifest] (null on one written before step 3) and each table's CSV text. */
interface ArchiveSource {
    val manifest: ArchiveManifest?

    /** The schema version the archive names (`flywayVersion` before step 3), null when it names none or `unknown`. */
    val schemaVersion: Int?

    val tables: Set<String>

    fun read(table: String): CharIterator
}
