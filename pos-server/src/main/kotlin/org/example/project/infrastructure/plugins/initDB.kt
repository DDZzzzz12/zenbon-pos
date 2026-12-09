package org.example.project.infrastructure.plugins

import com.zaxxer.hikari.HikariConfig
import kotlinx.coroutines.runBlocking
import org.example.project.core.config.TimezoneConfig
import org.example.project.database.BootSeeds
import org.example.project.database.DatabaseBootConfig
import org.example.project.database.DatabaseEngineSetting
import org.example.project.database.DatabaseFactory
import org.example.project.database.DatabaseMode
import org.example.project.database.DatabasePool
import org.example.project.database.DriftReportHolder
import org.example.project.database.EmbeddedDatabaseManager
import org.example.project.database.boot.BootSchema
import org.example.project.utils.config.AppConfig
import org.example.project.utils.config.YamlConfigLoader
import org.slf4j.LoggerFactory

private val logger = LoggerFactory.getLogger("Application.initDB")

/**
 * Initializes the database: pool and engine, then the schema, then the boot seeds (step 5 S6).
 *
 * The order is fixed and is the point of this function:
 * 1. [DatabaseFactory.init]: the pool (`stringtype=unspecified`, auto-commit on) and the engine over it.
 * 2. [BootSchema.prepare]: by [org.example.project.database.boot.BootState] either the baseline schema plus Flyway's
 *    baseline row (fresh), only the Flyway baseline row (tables without history that equal the baseline), Flyway migrate
 *    plus a report-only drift check (existing), or a refusal to start. Nothing repairs a drifted schema.
 * 3. [BootSeeds.bootstrapInitialData]: the seeds, each in its own write transaction. Never before step 2 is complete.
 *
 * Any failure closes the pool again, so a refused or failed boot cannot leave an initialised factory that a later
 * (idempotent) `initDB()` call would mistake for a prepared database. `runBlocking` is safe here: this runs on the boot
 * thread (`main`, test setup), never on a Ktor handler thread.
 */
fun initDB(
    dataSource: HikariConfig? = null,
    runMigrations: Boolean = true,
    configLoader: () -> AppConfig = { YamlConfigLoader.load() },
) {
    try {
        if (!DatabaseFactory.isInitialized()) {
            // Lazy: the configuration is read only when there is something to initialise, so an idempotent repeat
            // call during startup reads nothing. An explicit datasource (tests, mode-aware overload) is always Postgres.
            val boot = if (dataSource == null) DatabaseEngineSetting.resolve(configLoader()) else null
            if (boot is DatabaseBootConfig.Sqlite) {
                bootSqlite(boot)
                return
            }
            DatabaseFactory.init(dataSource ?: createDataSource())
            try {
                BootSchema.prepare(DatabaseFactory.getDataSource(), runMigrations)
                runBlocking { BootSeeds.bootstrapInitialData(DatabaseFactory.engine()) }
            } catch (e: Throwable) {
                DatabaseFactory.close()
                throw e
            }

            // Register TimezoneConfig as the global TimeProvider so that
            // platform/server-common's currentTimeStamp() uses the shop-configured timezone
            TimezoneConfig.registerAsTimeProvider()

            logger.info("Database schema initialization completed")
        } else {
            // Deliberate: repeated calls during startup must not rebuild the schema. Logged
            // because the skip is otherwise invisible: a caller handing in a *different*
            // datasource gets silence and an unschema'd database, and the failure surfaces
            // wherever that database is first read rather than here.
            logger.warn(
                "initDB: DatabaseFactory already initialized — skipping connection and schema setup. " +
                    "The supplied datasource is NOT used. Close the existing one first if you meant to switch.",
            )
        }
    } catch (e: Exception) {
        logger.error("Failed to initialize database", e)
        throw e
    }
}

/**
 * Boots the SQLite demo engine (test and demo only): the file is created from `InstallationSqliteSchema` (or refused,
 * see [DatabaseFactory.initSqlite]), then the boot seeds run. No Flyway, no schema drift check: SQLite has no migration
 * chain, so the drift holder is cleared and `/health` reports the engine instead. Any failure closes the engine again.
 */
private fun bootSqlite(boot: DatabaseBootConfig.Sqlite) {
    DatabaseFactory.initSqlite(boot.path, postgresDataDirectory = boot.postgresDataDirectory)
    try {
        DriftReportHolder.clear()
        runBlocking { BootSeeds.bootstrapInitialData(DatabaseFactory.engine()) }
    } catch (e: Throwable) {
        DatabaseFactory.close()
        throw e
    }
    TimezoneConfig.registerAsTimeProvider()
    logger.warn(
        "Database engine: SQLite (${boot.path.ifBlank { "standard location" }}). Test and demo only. Do not use this " +
            "for a real shop.",
    )
    logger.info("database.embedded.* and database.postgresql.* are not used with the SQLite engine and are ignored")
    logger.info("Database schema initialization completed")
}

/**
 * Boot-config-aware database initialization: [DatabaseBootConfig.Sqlite] boots the SQLite demo file; a Postgres config
 * takes the existing mode-aware path unchanged.
 *
 * @param boot what [DatabaseEngineSetting.resolve] returned
 * @param embeddedManager the running embedded PG manager (required for Postgres in EMBEDDED mode)
 */
fun initDB(
    boot: DatabaseBootConfig,
    embeddedManager: EmbeddedDatabaseManager? = null,
    runMigrations: Boolean = true,
) {
    when (boot) {
        is DatabaseBootConfig.Postgres -> initDB(boot.mode, embeddedManager, runMigrations)
        is DatabaseBootConfig.Sqlite ->
            try {
                if (!DatabaseFactory.isInitialized()) bootSqlite(boot)
            } catch (e: Exception) {
                logger.error("Failed to initialize database", e)
                throw e
            }
    }
}

/**
 * Mode-aware database initialization.
 *
 * - [DatabaseMode.EMBEDDED]: Uses [embeddedManager] to create a HikariConfig pointing
 *   at the embedded PostgreSQL instance. Pool settings are loaded from YAML.
 * - [DatabaseMode.EXTERNAL]: Delegates to the existing [createDataSource] flow
 *   that reads the full JDBC URL from YAML configuration.
 *
 * @param mode The database connection mode (EMBEDDED or EXTERNAL)
 * @param embeddedManager The running embedded PG manager (required when mode is EMBEDDED)
 * @param runMigrations Whether to run Flyway migrations (default: true)
 */
fun initDB(
    mode: DatabaseMode,
    embeddedManager: EmbeddedDatabaseManager? = null,
    runMigrations: Boolean = true,
) {
    val hikariConfig =
        when (mode) {
            DatabaseMode.EMBEDDED -> {
                requireNotNull(embeddedManager) { "EmbeddedDatabaseManager is required for EMBEDDED mode" }
                logger.info("Initializing database in EMBEDDED mode (port: ${embeddedManager.getPort()})")
                val poolConfig = createPoolConfig()
                embeddedManager.createHikariConfig(poolConfig)
            }
            DatabaseMode.EXTERNAL -> {
                logger.info("Initializing database in EXTERNAL mode")
                createDataSource()
            }
        }

    initDB(hikariConfig, runMigrations)
}

/**
 * Creates a full HikariConfig for external PostgreSQL connections.
 *
 * Reads JDBC URL, credentials, and pool settings from the `database.postgresql`
 * section of application.yaml.
 */
fun createDataSource(): HikariConfig {
    // Load configuration from application.yaml file using Typesafe Config
    logger.info("Initializing database connection from YAML configuration")
    val config = YamlConfigLoader.load().getConfig("database.postgresql")

    val hikariConfig =
        HikariConfig().apply {
            jdbcUrl = config.getString("url")
            username = config.getString("username")
            password =
                if (System.getenv("DB_PASSWORD") != null) {
                    System.getenv("DB_PASSWORD")
                } else {
                    config.getString("password")
                }
            driverClassName = config.getString("driver")

            // Connection pool settings for optimal performance
            maximumPoolSize = config.getInt("maximumPoolSize")
            minimumIdle = 5
            connectionTimeout = config.getLong("connectionTimeout")
            idleTimeout = config.getLong("idleTimeout")
            maxLifetime = config.getLong("maxLifetime")

            // Additional HikariCP optimizations
            isAutoCommit = config.getBoolean("isAutoCommit")
            transactionIsolation = "TRANSACTION_READ_COMMITTED"

            // Connection validation and health checks
            validationTimeout = 3000
            leakDetectionThreshold = 60000

            // Pool name for monitoring and debugging
            poolName = "PosServer-HikariCP"
        }

    return DatabasePool.configure(hikariConfig)
}

/**
 * Creates a HikariConfig with only pool settings (no JDBC URL or credentials).
 *
 * Used by [EmbeddedDatabaseManager.createHikariConfig] to apply the same pool tuning
 * (timeouts, pool size) as external mode, while the manager provides its own JDBC URL.
 *
 * @return HikariConfig populated with pool settings from `database.postgresql` YAML section
 */
fun createPoolConfig(): HikariConfig {
    val config = YamlConfigLoader.load().getConfig("database.postgresql")

    return HikariConfig()
        .apply {
            maximumPoolSize = config.getInt("maximumPoolSize")
            connectionTimeout = config.getLong("connectionTimeout")
            idleTimeout = config.getLong("idleTimeout")
            maxLifetime = config.getLong("maxLifetime")
            isAutoCommit = config.getBoolean("isAutoCommit")
        }.let { DatabasePool.configure(it) }
}
