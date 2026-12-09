package org.example.project.db.archive

/** Why an archive is not restored. Every refusal is raised before the live data changes, or rolls the load back. */
sealed class ArchiveRefusal(
    message: String,
) : Exception(message) {
    /** The archive carries no manifest; on SQLite only archives with one restore. */
    class NoManifest : ArchiveRefusal("the backup has no manifest (it was written before this version); on SQLite only backups with a manifest can be restored")

    /** The archive's schema version differs from this installation's, in a way this engine does not accept. */
    class SchemaVersionMismatch(
        val archive: Int?,
        val expected: Int,
        detail: String,
    ) : ArchiveRefusal("the backup is at database version ${archive ?: "unknown"}, this installation is at $expected; $detail")

    /** The archive's own content contradicts its manifest, or names a table this installation does not know. */
    class Damaged(
        val table: String,
        detail: String,
    ) : ArchiveRefusal("the backup is damaged: table $table $detail")

    /** The data as loaded differs from the manifest; the load was rolled back. */
    class LoadMismatch(
        val table: String,
        val expected: TableManifest,
        val actual: TableManifest,
    ) : ArchiveRefusal(
            "table $table holds ${actual.rows} rows (totals ${actual.totals}) after loading, the backup says " +
                "${expected.rows} (totals ${expected.totals}); nothing was restored and the database is unchanged",
        )
}
