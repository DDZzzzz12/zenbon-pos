package org.example.project.database

import app.cash.sqldelight.db.AfterVersion
import app.cash.sqldelight.db.QueryResult
import app.cash.sqldelight.db.SqlDriver
import app.cash.sqldelight.db.SqlSchema
import org.example.project.accounting.db.AccountingDatabase
import org.example.project.accounting.db.AccountingSqliteStubs
import org.example.project.backoffice.db.BackofficeDatabase
import org.example.project.backoffice.db.BackofficeSqliteStubs
import org.example.project.database.boot.StartupRefused
import org.example.project.db.sqlite.SqliteDrivers
import org.example.project.db.sqlite.SqliteEngine
import org.example.project.db.sqlite.SqliteMigrationChain
import org.example.project.db.sqlite.SqliteMigrationRefusal
import org.example.project.db.sqlite.SqliteMigrationStep
import org.example.project.db.sqlite.SqliteSchemaMigrator
import org.example.project.ecr.db.EcrDatabase
import org.example.project.ecr.db.EcrSqliteStubs
import org.example.project.fiscal.db.FiscalDatabase
import org.example.project.fiscal.db.FiscalSqliteStubs
import org.example.project.platform.db.PlatformDatabase
import org.slf4j.LoggerFactory
import java.io.File
import java.sql.DriverManager

/**
 * The SQLite schema of a whole installation: every area's schema in one file, each area's stubs of tables
 * another area owns skipped ([StubSkippingDriver]), so every table is created once, by its owner. SQLite resolves
 * a foreign key at write time, so the areas' order does not matter for their cross-area references.
 *
 * At [DatabaseSchemaVersion.CURRENT]. A file at an older version (down to [BASELINE_VERSION]) is upgraded by
 * [open] through the `db/sqlite-migration` step chain; [migrate] is not used by the server.
 */
object InstallationSqliteSchema : SqlSchema<QueryResult.Value<Unit>> {
    private val areas: List<Pair<SqlSchema<QueryResult.Value<Unit>>, Set<String>>> =
        listOf(
            PlatformDatabase.Schema to emptySet(),
            EcrDatabase.Schema to EcrSqliteStubs.TABLES,
            FiscalDatabase.Schema to FiscalSqliteStubs.TABLES,
            AccountingDatabase.Schema to AccountingSqliteStubs.TABLES,
            BackofficeDatabase.Schema to BackofficeSqliteStubs.TABLES,
        )

    /**
     * The oldest installation schema version the SQLite migration chain upgrades from (frozen as
     * `sqlite-baseline/schema-v142.sql` in the tests). Every later Flyway version needs a `db/sqlite-migration` step.
     */
    const val BASELINE_VERSION: Int = 142

    override val version: Long = DatabaseSchemaVersion.CURRENT.toLong()

    override fun create(driver: SqlDriver): QueryResult.Value<Unit> {
        areas.forEach { (schema, stubs) -> schema.create(StubSkippingDriver(driver, stubs)) }
        return QueryResult.Unit
    }

    override fun migrate(
        driver: SqlDriver,
        oldVersion: Long,
        newVersion: Long,
        vararg callbacks: AfterVersion,
    ): QueryResult.Value<Unit> = throw UnsupportedOperationException("SQLite files are upgraded by SqliteMigrationChain in open()")

    /** What a read-only look at a SQLite file found: its `PRAGMA user_version` and whether it holds any table. */
    data class Inspection(
        val userVersion: Int,
        val hasTables: Boolean,
    )

    /**
     * Looks at the file at [path] without modifying it: a read-only connection, so a refused file is never changed and
     * no `-wal` file is created for it. A missing or zero-byte file is [Inspection] `(0, false)`, unless its `-wal` file holds data (then the
     * real version is read from the WAL's page 1).
     */
    fun inspect(path: String): Inspection {
        val file = File(path)
        if (!file.exists()) return Inspection(0, false)
        if (file.length() == 0L) return if (walHoldsData(file)) inspectWalOnly(file) else Inspection(0, false)
        return inspectFile(file)
    }

    private fun walHoldsData(file: File): Boolean = File(file.path + "-wal").let { it.exists() && it.length() > 0L }

    /** A zero-byte main file whose data is only in its WAL: page 1 is read from the WAL (see [SqliteWalPageOne]). */
    private fun inspectWalOnly(file: File): Inspection {
        val found = SqliteWalPageOne.inspect(File(file.path + "-wal")) ?: return Inspection(0, false)
        return Inspection(found.first, found.second)
    }

    private fun inspectFile(file: File): Inspection {
        DriverManager.getConnection(SqliteReadOnlyUri.of(file)).use { connection ->
            connection.createStatement().use { statement ->
                val version =
                    statement.executeQuery("PRAGMA user_version").use {
                        it.next()
                        it.getInt(1)
                    }
                val tables =
                    statement.executeQuery("SELECT count(*) FROM sqlite_master WHERE type = 'table'").use {
                        it.next()
                        it.getInt(1)
                    }
                return Inspection(version, tables > 0)
            }
        }
    }

    /**
     * Opens the installation file at [path]. An empty file is created at [current]; a file at [current] is opened as is;
     * a file between [BASELINE_VERSION] and [current] is first copied to `<path>.pre-v{from}` (read-only look, before the
     * writable driver opens; an older copy of that name is replaced) and then upgraded by [steps] in one transaction.
     *
     * @param makeCopy creates the pre-upgrade copy (injectable for tests)
     * @throws StartupRefused S4 (below the baseline), S12 (newer than [current]), S16 (the pre-upgrade copy could not be
     *   made or verified) or S13 (a step failed; file unchanged)
     */
    fun open(
        path: String,
        steps: List<SqliteMigrationStep> = SqliteMigrationResources.load(),
        current: Int = DatabaseSchemaVersion.CURRENT,
        makeCopy: (String, Int) -> File = SqliteUpgradeCopy::make,
    ): SqliteEngine {
        val found = inspect(path).userVersion
        if (found != 0) refuseUnsupported(path, found, current)
        val copy = if (found in 1 until current) copyBeforeUpgrade(path, found, makeCopy) else null
        val driver = SqliteDrivers.openFile(path)
        try {
            if (found == 0) {
                SqliteSchemaMigrator.ensure(driver, current, listOf(this))
            } else if (found < current) {
                upgrade(driver, path, found, current, steps, checkNotNull(copy))
            }
        } catch (e: Exception) {
            driver.close()
            throw e
        }
        return SqliteEngine(driver)
    }

    /** S16: a failure while creating the pre-upgrade copy refuses the start; the file is untouched. */
    private fun copyBeforeUpgrade(
        path: String,
        from: Int,
        makeCopy: (String, Int) -> File,
    ): File =
        try {
            makeCopy(path, from)
        } catch (e: Exception) {
            val reason = e.message ?: e.javaClass.simpleName
            throw StartupRefused(SqliteRefusalMessage.upgradeCopyFailed(path, reason), emptyList())
        }

    private fun refuseUnsupported(
        path: String,
        found: Int,
        current: Int,
    ) {
        if (found < BASELINE_VERSION) throw StartupRefused(SqliteRefusalMessage.tooOld(path, found, BASELINE_VERSION), emptyList())
        if (found > current) throw StartupRefused(SqliteRefusalMessage.tooNew(path, found, current), emptyList())
    }

    private fun upgrade(
        driver: SqlDriver,
        path: String,
        from: Int,
        to: Int,
        steps: List<SqliteMigrationStep>,
        copy: File,
    ) {
        try {
            // A table rebuild needs foreign key enforcement off from connection open (see SqliteMigrationChain), so the
            // chain runs on its own driver; the normal driver (enforcement on) is used again afterwards.
            val migrationDriver = SqliteDrivers.openFile(path, foreignKeys = false)
            try {
                SqliteMigrationChain.migrate(migrationDriver, from, to, steps)
            } finally {
                migrationDriver.close()
            }
        } catch (e: SqliteMigrationRefusal) {
            val reason = (e.cause ?: e).message ?: e.javaClass.simpleName
            throw StartupRefused(SqliteRefusalMessage.upgradeFailed(path, from, to, reason, copy.path), emptyList())
        }
        logger.info(SqliteRefusalMessage.upgradedLog(path, from, to, copy.path))
    }

    private val logger = LoggerFactory.getLogger(InstallationSqliteSchema::class.java)
}
