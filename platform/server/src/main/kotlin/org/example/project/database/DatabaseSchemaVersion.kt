package org.example.project.database

/**
 * The one schema version both engines share (spec §7): the highest Flyway migration of this build. Postgres
 * records it in `flyway_schema_history`, a SQLite installation file in `PRAGMA user_version`, and every backup
 * archive in its manifest.
 *
 * Kept by hand: every new migration bumps it, and `DatabaseSchemaVersionTest` fails until it does. A SQLite file
 * at an older version (down to `InstallationSqliteSchema.BASELINE_VERSION`) is upgraded on boot by the step files in
 * `db/sqlite-migration`, so every bump also needs `V{N}__*.sql` there (`SqliteStepParityTest` fails until it exists).
 */
object DatabaseSchemaVersion {
    const val CURRENT: Int = 144
}
