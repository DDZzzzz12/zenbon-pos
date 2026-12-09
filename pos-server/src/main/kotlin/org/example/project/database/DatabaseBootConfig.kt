package org.example.project.database

/**
 * What the server boots on, resolved from the configuration before any database exists (see [DatabaseEngineSetting]).
 *
 * [Postgres] is the default and the only engine for a real shop. [Sqlite] is test and demo only: one file created from
 * `InstallationSqliteSchema`; a file from schema version 142 on is upgraded on boot by `SqliteMigrationChain` (a
 * `<file>.pre-v<N>` copy is kept), a file older than 142 or newer than the server is refused.
 */
sealed interface DatabaseBootConfig {
    /** PostgreSQL, bundled ([DatabaseMode.EMBEDDED]) or operator-managed ([DatabaseMode.EXTERNAL]). */
    data class Postgres(
        val mode: DatabaseMode,
    ) : DatabaseBootConfig

    /**
     * One SQLite file. [path] is what the operator configured (`SQLITE_PATH` / `database.sqlite.path`); a blank value
     * means the standard location, which `SqliteLocation` fills in. [postgresDataDirectory] is the configured embedded
     * PostgreSQL data directory (blank = standard), looked at by [EngineSwitchGuard] only.
     */
    data class Sqlite(
        val path: String,
        val postgresDataDirectory: String = "",
    ) : DatabaseBootConfig
}
