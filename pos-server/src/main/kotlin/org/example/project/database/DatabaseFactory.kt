/**
 * Database factory: owns the server's one connection pool and the one database engine on it.
 *
 * Since step 5 S6 (the boot switch) there is no Exposed `Database`, no transaction manager and no bridge here: the pool
 * is a Hikari pool built through [DatabasePool] (`stringtype=unspecified`, auto-commit on), and every repository, the
 * `Transactor` and the write lock run on the [PostgresEngine] over it. Schema preparation and the boot seeds are the
 * business of `initDB`, not of this object.
 *
 * @since 1.0.0
 */
package org.example.project.database

import com.zaxxer.hikari.HikariConfig
import com.zaxxer.hikari.HikariDataSource
import org.example.project.database.boot.StartupRefused
import org.example.project.db.DatabaseEngine
import org.example.project.db.EngineKind
import org.example.project.db.postgres.PostgresEngine
import org.example.project.db.sqlite.SqliteMigrationStep
import org.example.project.infrastructure.plugins.createDataSource
import org.example.project.utils.OsUtils
import org.slf4j.LoggerFactory
import java.io.File

/**
 * Singleton holder of the connection pool and the [DatabaseEngine].
 *
 * Shutdown order is the caller's: stop the workers and the scheduler, stop the server, then [close] (engine, then pool).
 * A process runs on one factory for its whole life; an in-process stop/start is not a supported path.
 */
object DatabaseFactory {
    private val logger = LoggerFactory.getLogger(DatabaseFactory::class.java)

    @Volatile
    private var dataSource: HikariDataSource? = null

    @Volatile
    private var engine: DatabaseEngine? = null

    /** The SQLite file [initSqlite] opened, null on PostgreSQL; the update rollback advice names its `.pre-v` copy. */
    @Volatile
    private var sqliteFile: File? = null

    /** The SQLite file the process runs on, or null when the engine is not SQLite or was adopted. */
    fun sqliteFile(): File? = sqliteFile

    /** False for a pool and engine [adopt]ed from a test, which stay the test's to close. */
    @Volatile
    private var owned: Boolean = true

    /**
     * Opens the pool and the engine. [hikariConfig] is passed through [DatabasePool.configure], so a caller cannot
     * forget `stringtype=unspecified` or leave auto-commit off (the engine's driver refuses a pool without it).
     * Closes a pool of an earlier initialisation first. When the engine cannot be built (for instance a URL-borne
     * `stringtype=varchar`) the pool is closed again and the error is rethrown.
     *
     * @param hikariConfig the pool configuration; the YAML one when null
     */
    @Synchronized
    fun init(hikariConfig: HikariConfig? = null) {
        if (isInitialized()) {
            logger.info("Closing existing database connection before re-initialization")
            close()
        }
        try {
            val pool = HikariDataSource(DatabasePool.configure(hikariConfig ?: createDataSource()))
            val newEngine =
                try {
                    PostgresEngine(pool)
                } catch (e: Exception) {
                    pool.close()
                    throw e
                }
            dataSource = pool
            engine = newEngine
            owned = true
            logger.info("Database connection initialized successfully")
        } catch (e: Exception) {
            logger.error("Failed to initialize database connection", e)
            throw e
        }
    }

    /**
     * Opens the SQLite demo file (test and demo only; see [DatabaseEngineSetting]) and makes its engine the process's
     * database; there is no pool. Closes an earlier initialisation first. The file is inspected read-only before it is
     * opened, so a refused file is never modified: a file with tables but no version marker is refused with S5, one below the baseline with S4, one newer than the server with S12, an unusable place with S3. A newly created file gets owner-only permissions
     * where POSIX allows.
     *
     * @param path the configured path, blank for the standard location
     * @param appDataDirectory the application data directory the standard location hangs off
     * @param postgresDataDirectory the configured embedded PostgreSQL data directory, blank for the standard one
     * @throws StartupRefused with the German text S3, S4, S5, S12 or S14
     */
    @Synchronized
    fun initSqlite(
        path: String,
        appDataDirectory: String = OsUtils.getAppDataDirectory(),
        steps: List<SqliteMigrationStep> = SqliteMigrationResources.load(),
        current: Int = DatabaseSchemaVersion.CURRENT,
        postgresDataDirectory: String = "",
    ) {
        if (isInitialized()) {
            logger.info("Closing existing database connection before re-initialization")
            close()
        }
        val file = SqliteLocation.resolve(path, appDataDirectory)
        val existed = file.exists() && file.length() > 0L
        EngineSwitchGuard.checkBeforeSqlite(file, EngineSwitchGuard.postgresDataDirectory(postgresDataDirectory, appDataDirectory))
        checkInspection(file, current)
        val newEngine =
            try {
                InstallationSqliteSchema.open(file.path, steps, current)
            } catch (e: StartupRefused) {
                throw e
            } catch (e: Exception) {
                logger.error("Failed to open the SQLite database {}", file.path, e)
                throw StartupRefused(SqliteRefusalMessage.unusable(file.path, e.message ?: e.javaClass.simpleName), emptyList())
            }
        if (!existed) OwnerOnlyFile.restrict(file)
        dataSource = null
        engine = newEngine
        owned = true
        sqliteFile = file
        logger.info("SQLite database opened: {}", file.path)
    }

    private fun checkInspection(
        file: File,
        expected: Int,
    ) {
        val inspection =
            try {
                InstallationSqliteSchema.inspect(file.path)
            } catch (e: Exception) {
                throw StartupRefused(SqliteRefusalMessage.unusable(file.path, e.message ?: e.javaClass.simpleName), emptyList())
            }
        val found = inspection.userVersion
        when {
            found == 0 && inspection.hasTables -> throw StartupRefused(SqliteRefusalMessage.foreignFile(file.path), emptyList())
            found != 0 && found < InstallationSqliteSchema.BASELINE_VERSION ->
                throw StartupRefused(SqliteRefusalMessage.tooOld(file.path, found, InstallationSqliteSchema.BASELINE_VERSION), emptyList())
            found > expected -> throw StartupRefused(SqliteRefusalMessage.tooNew(file.path, found, expected), emptyList())
        }
    }

    /** The kind of the database engine in use. @throws IllegalStateException when nothing is initialised */
    fun kind(): EngineKind = engine().kind

    /**
     * Makes [pool] and [databaseEngine] the process's database without owning them: the host test harness (`testApp`)
     * runs the application on a test's own database, and that test closes both. [close] then only forgets them.
     * [pool] may be null when a test has no pool to hand over (then [getDataSource] fails with a clear message).
     */
    @Synchronized
    fun adopt(
        pool: HikariDataSource?,
        databaseEngine: DatabaseEngine,
    ) {
        if (isInitialized()) close()
        dataSource = pool
        engine = databaseEngine
        owned = false
    }

    /**
     * The database engine every repository and the transactor run on.
     *
     * @throws IllegalStateException when [init] has not run (a Koin binding evaluated before `initDB`)
     */
    fun engine(): DatabaseEngine = checkNotNull(engine) { "Database not initialized. Call initDB() (DatabaseFactory.init) first." }

    /**
     * Closes the engine and then the pool (an adopted pair is only forgotten), and clears both. Idempotent.
     * Call it last at shutdown, after the workers, the scheduler and the server have stopped.
     */
    @Synchronized
    fun close() {
        val pool = dataSource
        val current = engine
        val wasOwned = owned
        dataSource = null
        engine = null
        sqliteFile = null
        owned = true
        if (!wasOwned || (pool == null && current == null)) return
        logger.info("Closing database connection")
        runCatching { current?.close() }.onFailure { logger.warn("Closing the database engine failed", it) }
        pool?.close()
        logger.info("Database connection closed")
    }

    /** True while an engine is held and its pool is open. */
    fun isInitialized(): Boolean = engine != null && dataSource?.isClosed != true

    /**
     * The pool's data source, for Flyway, the baseline, the drift check, backup and restore (raw JDBC).
     *
     * @throws IllegalStateException if the data source is not initialized
     */
    fun getDataSource(): HikariDataSource =
        checkNotNull(dataSource) {
            if (engine?.kind == EngineKind.SQLITE) {
                "The database engine is SQLite (test/demo only): there is no JDBC connection pool."
            } else {
                "DataSource not initialized. Call init() first."
            }
        }

    /** Current connection pool statistics for monitoring; empty before [init]. */
    fun getConnectionPoolStats(): Map<String, Any> {
        val pool = dataSource ?: return emptyMap()
        val mxBean = pool.hikariPoolMXBean ?: return emptyMap()
        return mapOf(
            "activeConnections" to mxBean.activeConnections,
            "idleConnections" to mxBean.idleConnections,
            "totalConnections" to mxBean.totalConnections,
            "threadsAwaitingConnection" to mxBean.threadsAwaitingConnection,
            "maximumPoolSize" to pool.maximumPoolSize,
            "poolName" to pool.poolName,
        )
    }
}
