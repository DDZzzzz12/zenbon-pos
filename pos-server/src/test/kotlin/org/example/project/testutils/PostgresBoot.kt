package org.example.project.testutils

import com.zaxxer.hikari.HikariConfig
import org.example.project.database.DatabaseFactory
import org.example.project.infrastructure.plugins.initDB
import org.example.project.utils.log.AuditBridge
import org.koin.core.context.stopKoin

/**
 * The boot of `@Tag("postgres")` classes that drive the real `initDB` on their own embedded server: [setup] is
 * `initDB(config, runMigrations)` after closing whatever pool an earlier class left, [teardown] closes the pool.
 *
 * `initDB` begins with `if (!DatabaseFactory.isInitialized())` and does nothing while a pool is open, so a class that
 * forgot to close it would silently run against the previous class's database; [setup] closes first for that reason.
 */
object PostgresBoot {
    /**
     * Boots [config] (a database no other test has used, e.g. `PostgresTestDatabase.freshDatabaseConfig()`): the baseline
     * schema, Flyway's baseline row when [runMigrations], the boot seeds. The legacy static audit helpers get the engine,
     * as the Koin binding gives it to the server.
     */
    fun setup(
        config: HikariConfig,
        runMigrations: Boolean = false,
    ) {
        stopKoin()
        DatabaseFactory.close()
        initDB(config, runMigrations)
        AuditBridge.install(DatabaseFactory.engine())
    }

    fun teardown() {
        try {
            DatabaseFactory.close()
            stopKoin()
        } finally {
            // initDB registered TimezoneConfig as the global time provider; do not leak it or its zone cache to the next class.
            TestGlobalState.restoreTimeDefaults()
        }
    }
}
