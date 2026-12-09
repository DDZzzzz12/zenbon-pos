package org.example.project.db.sqlite

/** Why a SQLite file could not be upgraded. The file is unchanged in every case. */
sealed class SqliteMigrationRefusal(
    message: String,
    cause: Throwable? = null,
) : RuntimeException(message, cause) {
    /** The file is at [found], below the [oldestSupported] version this build can upgrade from. */
    class TooOld(
        val found: Int,
        val oldestSupported: Int,
    ) : SqliteMigrationRefusal("SQLite file is at schema version $found; the oldest upgradable version is $oldestSupported")

    /** The file is at [found], newer than [newestKnown], the newest version this build knows. */
    class TooNew(
        val found: Int,
        val newestKnown: Int,
    ) : SqliteMigrationRefusal("SQLite file is at schema version $found; this build only knows up to $newestKnown")

    /** The step for [version] failed (or the foreign key check after it); the whole upgrade was rolled back. */
    class StepFailed(
        val version: Int,
        cause: Throwable,
    ) : SqliteMigrationRefusal("SQLite upgrade step $version failed: ${cause.message}", cause)
}
