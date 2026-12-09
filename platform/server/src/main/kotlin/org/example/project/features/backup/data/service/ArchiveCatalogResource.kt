package org.example.project.features.backup.data.service

import org.example.project.db.archive.ArchiveCatalog
import org.example.project.db.archive.ArchiveCatalogTsv

/** The archive column catalog shipped as `db/archive-columns.tsv` (checked against a fresh install by `ArchiveCatalogSnapshotPostgresTest`). */
object ArchiveCatalogResource {
    const val PATH = "db/archive-columns.tsv"

    val catalog: ArchiveCatalog by lazy { load() }

    private fun load(): ArchiveCatalog {
        val text =
            ArchiveCatalogResource::class.java.classLoader
                .getResourceAsStream(PATH)
                ?.use { it.readBytes().decodeToString() }
                ?: error("$PATH is missing from the classpath")
        return ArchiveCatalogTsv.parse(text)
    }
}
