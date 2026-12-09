package org.example.project.database

import org.example.project.database.boot.StartupRefused
import java.io.File

/**
 * Where the SQLite demo file lives and whether the server may use that place (test and demo engine only).
 *
 * A blank configured path means `<appdata>/.data/sqlite/zenbon.db`, next to `.data/postgresql` and `.data/log`. The
 * parent directory is created; a directory in place of the file, an unwritable parent or an unreadable or read-only
 * file is refused with the German text S3.
 */
object SqliteLocation {
    private const val DEFAULT_RELATIVE = ".data/sqlite/zenbon.db"

    /**
     * @param configured `SQLITE_PATH` / `database.sqlite.path`, blank for the standard location
     * @param appDataDirectory the application data directory the standard location hangs off
     * @return the absolute file to open (it need not exist yet)
     * @throws StartupRefused with S3 when the place is unusable
     */
    fun resolve(
        configured: String,
        appDataDirectory: String,
    ): File {
        val file = locate(configured, appDataDirectory)
        if (file.isDirectory) refuse(file, "it is a directory")
        val parent = file.parentFile
        if (parent != null && !parent.isDirectory && !parent.mkdirs()) refuse(file, "the directory ${parent.path} cannot be created")
        if (parent != null && !parent.canWrite()) refuse(file, "the directory ${parent.path} is not writable")
        if (file.exists() && !(file.canRead() && file.canWrite())) refuse(file, "the file is not readable and writable")
        return file
    }

    /** The file the configuration points at, without creating or checking anything. */
    fun locate(
        configured: String,
        appDataDirectory: String,
    ): File =
        if (configured.isBlank()) {
            File(appDataDirectory, DEFAULT_RELATIVE)
        } else {
            File(configured.trim())
        }.absoluteFile

    private fun refuse(
        file: File,
        reason: String,
    ): Nothing = throw StartupRefused(SqliteRefusalMessage.unusable(file.path, reason), emptyList())
}
