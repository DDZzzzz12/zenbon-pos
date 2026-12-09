package org.example.project.database

import org.example.project.database.boot.StartupRefused
import java.io.File

/**
 * Refuses a boot that would silently start an empty database next to the real data of the other engine: the setting
 * `DATABASE_ENGINE` was switched, the new engine has no data of its own, and the old one does (S14, S15). Looks at the
 * file system only and changes nothing. A target engine that already holds data is never refused; external PostgreSQL
 * is not affected (the server has no way to look at it).
 */
object EngineSwitchGuard {
    private const val DEFAULT_POSTGRES_RELATIVE = ".data/postgresql"

    /** The embedded PostgreSQL data directory: [configured], or `<appdata>/.data/postgresql` when blank. */
    fun postgresDataDirectory(
        configured: String,
        appDataDirectory: String,
    ): File = if (configured.isBlank()) File(appDataDirectory, DEFAULT_POSTGRES_RELATIVE) else File(configured.trim())

    /**
     * Engine `sqlite`: refuses when [sqliteFile] is missing or empty and [postgresDataDirectory] holds files (S14).
     *
     * @throws StartupRefused with S14
     */
    fun checkBeforeSqlite(
        sqliteFile: File,
        postgresDataDirectory: File,
    ) {
        if (hasSqliteData(sqliteFile) || !hasPostgresData(postgresDataDirectory)) return
        throw StartupRefused(SqliteRefusalMessage.sqliteBesidePostgresData(sqliteFile.path, postgresDataDirectory.path), emptyList())
    }

    /**
     * Engine `postgres` in embedded mode: refuses when [postgresDataDirectory] is missing or empty and [sqliteFile] holds
     * data (S15).
     *
     * @throws StartupRefused with S15
     */
    fun checkBeforeEmbeddedPostgres(
        postgresDataDirectory: File,
        sqliteFile: File,
    ) {
        if (hasPostgresData(postgresDataDirectory) || !hasSqliteData(sqliteFile)) return
        throw StartupRefused(SqliteRefusalMessage.postgresBesideSqliteData(postgresDataDirectory.path, sqliteFile.path), emptyList())
    }

    private fun hasPostgresData(directory: File): Boolean = directory.isDirectory && !directory.list().isNullOrEmpty()

    private fun hasSqliteData(file: File): Boolean = file.isFile && file.length() > 0L
}
