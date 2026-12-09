package org.example.project.db.sqlite

import android.content.Context
import androidx.sqlite.db.SupportSQLiteDatabase
import androidx.sqlite.db.SupportSQLiteOpenHelper
import app.cash.sqldelight.db.AfterVersion
import app.cash.sqldelight.db.QueryResult
import app.cash.sqldelight.db.SqlDriver
import app.cash.sqldelight.db.SqlSchema
import app.cash.sqldelight.driver.android.AndroidSqliteDriver

/**
 * Opens the Android SQLite driver with WAL, `synchronous=FULL` (a committed, TSE-signed bill must
 * survive a power loss, spec §4.3) and enforced foreign keys.
 *
 * On Android this factory **replaces [SqliteSchemaMigrator.ensure]**: the platform open helper owns
 * `PRAGMA user_version`, so the schema is brought to [schemaVersion] here. An empty file gets every one
 * of [schemas] created at [schemaVersion] (inside the helper's transaction); the same version opens as
 * is; any other version is refused on open with [SqliteSchemaMigrator.versionRefusal], as in-place
 * migration is not supported. Do not call `ensure` on a driver this factory opened.
 */
object SqliteDrivers {
    fun open(
        context: Context,
        name: String,
        schemaVersion: Int,
        schemas: List<SqlSchema<QueryResult.Value<Unit>>>,
    ): SqlDriver {
        require(schemaVersion > 0) { "schemaVersion must be positive, got $schemaVersion" }
        val combined = combine(schemaVersion, schemas)
        return AndroidSqliteDriver(schema = combined, context = context, name = name, callback = schemaCallback(combined))
    }

    /** All [schemas] as one, at the application-wide [schemaVersion]; it never migrates. */
    private fun combine(
        schemaVersion: Int,
        schemas: List<SqlSchema<QueryResult.Value<Unit>>>,
    ): SqlSchema<QueryResult.Value<Unit>> =
        object : SqlSchema<QueryResult.Value<Unit>> {
            override val version: Long = schemaVersion.toLong()

            override fun create(driver: SqlDriver): QueryResult.Value<Unit> {
                schemas.forEach { it.create(driver) }
                return QueryResult.Unit
            }

            override fun migrate(
                driver: SqlDriver,
                oldVersion: Long,
                newVersion: Long,
                vararg callbacks: AfterVersion,
            ): QueryResult.Value<Unit> = throw IllegalStateException(SqliteSchemaMigrator.versionRefusal(oldVersion.toInt(), newVersion.toInt()))
        }

    /** Owns `user_version`: creates [schema] on an empty file, refuses any other version. */
    private fun schemaCallback(schema: SqlSchema<QueryResult.Value<Unit>>): SupportSQLiteOpenHelper.Callback =
        object : SupportSQLiteOpenHelper.Callback(schema.version.toInt()) {
            override fun onConfigure(db: SupportSQLiteDatabase) {
                db.enableWriteAheadLogging()
                db.setForeignKeyConstraintsEnabled(true)
                // After enabling WAL: switching the journal mode resets the connection's sync mode to the
                // platform's WAL default (NORMAL), which can lose the last commits on power loss.
                db.execSQL("PRAGMA synchronous = FULL")
            }

            override fun onCreate(db: SupportSQLiteDatabase) {
                schema.create(AndroidSqliteDriver(db))
            }

            override fun onUpgrade(
                db: SupportSQLiteDatabase,
                oldVersion: Int,
                newVersion: Int,
            ): Unit = throw IllegalStateException(SqliteSchemaMigrator.versionRefusal(current = oldVersion, expected = newVersion))

            override fun onDowngrade(
                db: SupportSQLiteDatabase,
                oldVersion: Int,
                newVersion: Int,
            ): Unit = throw IllegalStateException(SqliteSchemaMigrator.versionRefusal(current = oldVersion, expected = newVersion))
        }
}
