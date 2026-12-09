package org.example.project.db.sqlite

import app.cash.sqldelight.TransacterImpl
import app.cash.sqldelight.db.QueryResult
import app.cash.sqldelight.db.SqlDriver
import app.cash.sqldelight.db.SqlSchema

/**
 * Brings a SQLite file to one application-wide [schemaVersion], kept in `PRAGMA user_version`.
 * An empty file (version 0) gets every schema created; the same version is a no-op; any other
 * version is refused here: upgrading an older file is [SqliteMigrationChain]'s job, which the caller (the server's
 * `InstallationSqliteSchema.open`) runs before this check.
 *
 * Used where the caller owns the driver (the JVM `SqliteDrivers.openFile`). On Android the
 * `SqliteDrivers.open` factory replaces [ensure]: its open helper owns `user_version` itself and refuses
 * a mismatch with the same [versionRefusal] text.
 */
object SqliteSchemaMigrator {
    fun ensure(
        driver: SqlDriver,
        schemaVersion: Int,
        schemas: List<SqlSchema<QueryResult.Value<Unit>>>,
    ) {
        require(schemaVersion > 0) { "schemaVersion must be positive, got $schemaVersion" }
        val current = userVersion(driver)
        if (current == schemaVersion) return
        check(current == 0) { versionRefusal(current = current, expected = schemaVersion) }
        // One transaction (user_version is transactional): a failing create leaves the file empty at version 0.
        object : TransacterImpl(driver) {}.transaction {
            schemas.forEach { it.create(driver) }
            driver.execute(null, "PRAGMA user_version = $schemaVersion", 0)
        }
    }

    /** The refusal for a file at schema version [current] when this build expects [expected]. */
    fun versionRefusal(
        current: Int,
        expected: Int,
    ): String = "Database is at schema version $current but this build expects $expected"

    private fun userVersion(driver: SqlDriver): Int =
        driver
            .executeQuery(
                null,
                "PRAGMA user_version",
                { cursor ->
                    cursor.next()
                    QueryResult.Value((cursor.getLong(0) ?: 0L).toInt())
                },
                0,
            ).value
}
