package org.example.project.db.sqlite

import app.cash.sqldelight.TransacterImpl
import app.cash.sqldelight.db.QueryResult
import app.cash.sqldelight.db.SqlDriver

/**
 * Upgrades a SQLite file from schema version `from` to `to` by running the [SqliteMigrationStep]s in between, all in
 * one transaction: either every step is applied and `PRAGMA user_version` is `to`, or the file is as it was.
 *
 * The driver MUST be one opened with foreign key enforcement off (`SqliteDrivers.openFile(path, foreignKeys = false)`);
 * [migrate] refuses any other with `IllegalArgumentException` before it runs anything. This is SQLite's official
 * procedure for changing a table: `DROP TABLE` runs an implicit `DELETE FROM`, which fires the children's
 * `ON DELETE CASCADE` and `ON DELETE SET NULL` even under `PRAGMA defer_foreign_keys`, and `PRAGMA foreign_keys` is a
 * no-op inside a transaction, so enforcement has to be off from the moment the connection is opened (the driver
 * closes the connection after each statement outside a transaction, so the driver's property carries it, not a
 * PRAGMA). Before the commit `PRAGMA foreign_key_check` must come back empty, so a rebuild that leaves a dangling
 * reference is rolled back. Normal operation runs on another driver, with enforcement on.
 *
 * Rebuild recipe for a table that other tables reference: `CREATE TABLE t_bak AS SELECT ...`, `DROP TABLE t`,
 * `CREATE TABLE t (new shape)`, `INSERT INTO t ... SELECT ... FROM t_bak`, `DROP TABLE t_bak`, then the indexes. The
 * create-new / drop-old / rename-new recipe does not work: the rename rewrites the children's foreign keys to the
 * dropped name.
 */
object SqliteMigrationChain {
    /** The steps with `from < version <= to`, ascending. Fails on a gap or a duplicate, naming the version. */
    fun plan(
        from: Int,
        to: Int,
        steps: List<SqliteMigrationStep>,
    ): List<SqliteMigrationStep> {
        val wanted = steps.filter { it.version in (from + 1)..to }.sortedBy { it.version }
        wanted.groupBy { it.version }.forEach { (version, same) ->
            check(same.size == 1) { "Duplicate SQLite migration step for version $version" }
        }
        ((from + 1)..to).forEach { version ->
            check(wanted.any { it.version == version }) { "Missing SQLite migration step for version $version" }
        }
        return wanted
    }

    fun migrate(
        driver: SqlDriver,
        from: Int,
        to: Int,
        steps: List<SqliteMigrationStep>,
    ) {
        if (from > to) throw SqliteMigrationRefusal.TooNew(found = from, newestKnown = to)
        if (from == to) return
        val planned =
            try {
                plan(from, to, steps)
            } catch (e: IllegalStateException) {
                throw SqliteMigrationRefusal.StepFailed(from + 1, e)
            }
        require(!foreignKeysEnforced(driver)) {
            "SqliteMigrationChain needs a driver opened with foreign key enforcement off (SqliteDrivers.openFile(path, foreignKeys = false))"
        }
        var running = from + 1
        try {
            object : TransacterImpl(driver) {}.transaction {
                planned.forEach { step ->
                    running = step.version
                    step.statements.forEach { driver.execute(null, it, 0) }
                }
                running = to
                check(!hasForeignKeyViolation(driver)) { "foreign_key_check reported a dangling reference" }
                driver.execute(null, "PRAGMA user_version = $to", 0)
            }
        } catch (e: SqliteMigrationRefusal) {
            throw e
        } catch (e: Exception) {
            throw SqliteMigrationRefusal.StepFailed(running, e)
        }
    }

    private fun foreignKeysEnforced(driver: SqlDriver): Boolean =
        driver
            .executeQuery(
                null,
                "PRAGMA foreign_keys",
                { cursor -> QueryResult.Value(cursor.next().value && cursor.getLong(0) == 1L) },
                0,
            ).value

    private fun hasForeignKeyViolation(driver: SqlDriver): Boolean =
        driver
            .executeQuery(
                null,
                "PRAGMA foreign_key_check",
                { cursor -> QueryResult.Value(cursor.next().value) },
                0,
            ).value
}
