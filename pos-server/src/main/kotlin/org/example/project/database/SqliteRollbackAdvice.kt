package org.example.project.database

import java.io.File

/**
 * The recovery sentence of the "update did not take" audit entry on SQLite. The pre-apply backup archive is of the old
 * version and a SQLite restore needs the same schema version, so it cannot be restored into a file the new build has
 * already upgraded; the way back is the `<file>.pre-v{N}` copy [SqliteUpgradeCopy] made before the upgrade.
 */
object SqliteRollbackAdvice {
    /**
     * @param sqliteFile the file the server runs on, null when unknown
     * @param backupArchive the pre-apply backup archive named in the update marker
     */
    fun text(
        sqliteFile: File?,
        backupArchive: String,
    ): String {
        val copy = sqliteFile?.let { latestCopy(it)?.path ?: "${it.path}.pre-v<old schema version>" } ?: "<database file>.pre-v<old schema version>"
        val file = sqliteFile?.path ?: "the SQLite database file"
        return "the SQLite file $file may already have been upgraded by the new build, and the pre-apply backup archive " +
            "$backupArchive cannot be restored into an upgraded file (a SQLite restore needs the same version). " +
            "Stop the server, put the copy $copy (made before the upgrade, next to the database file) in place of the " +
            "database file, and start the older program version"
    }

    /** The most recently written `<file>.pre-v*` next to [file], or null when there is none. */
    fun latestCopy(file: File): File? =
        file.absoluteFile.parentFile
            ?.listFiles { candidate -> candidate.name.startsWith(file.name + ".pre-v") && !candidate.name.endsWith(".tmp") }
            ?.maxByOrNull { it.lastModified() }
}
