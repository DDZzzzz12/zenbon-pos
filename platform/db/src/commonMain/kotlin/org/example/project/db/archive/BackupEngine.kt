package org.example.project.db.archive

import org.example.project.db.EngineKind

/**
 * Writes and reads the engine-neutral archive (spec §7): one canonical CSV per table plus a manifest. Postgres
 * keeps `COPY`; SQLite uses batched inserts in one transaction. The container (ZIP, documents folder) is the
 * caller's.
 */
interface BackupEngine {
    val kind: EngineKind

    /** The database product and version, for the archive's metadata (`PostgreSQL 16.4`, `SQLite 3.45.1`). */
    suspend fun productVersion(): String

    /** This database's schema version; null when it cannot be read. */
    suspend fun schemaVersion(): Int?

    /** Whether [table] exists and holds any row. */
    suspend fun hasRows(table: String): Boolean

    /** Writes every table to [sink] and returns what was written. */
    suspend fun write(sink: ArchiveSink): ArchiveManifest

    /**
     * Throws the [ArchiveRefusal] [restore] would raise up front for [source] (no manifest, a schema version this
     * engine does not accept), touching nothing. The caller runs it before the pre-restore safety backup, so a
     * refused archive writes none (QA rt65 F8). [restore] still checks for itself.
     */
    suspend fun checkRestorable(source: ArchiveSource)

    /** Replaces every row with [source]'s, all or nothing; throws [ArchiveRefusal] when it must not or did not fit. */
    suspend fun restore(
        source: ArchiveSource,
        steps: RestoreSteps,
    )
}
