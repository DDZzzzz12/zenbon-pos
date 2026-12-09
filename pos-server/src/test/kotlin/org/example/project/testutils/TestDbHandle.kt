package org.example.project.testutils

import com.zaxxer.hikari.HikariConfig
import com.zaxxer.hikari.HikariDataSource
import org.example.project.database.DatabasePool
import org.example.project.db.DatabaseEngine
import org.example.project.db.postgres.PostgresEngine
import org.example.project.db.testing.EmbeddedPostgresServer
import javax.sql.DataSource

/**
 * One test's own database from [TestDb]: a copy of the fresh-install template, a small pool over it and a
 * [PostgresEngine] on that pool. [close] closes the engine and the pool and drops the database.
 */
class TestDbHandle internal constructor(
    private val copy: DataSource,
) : TestDatabase {
    /** The pool the engine runs on (a Hikari pool through [DatabasePool], like production's). */
    val pool: HikariDataSource =
        HikariDataSource(
            DatabasePool.configure(
                HikariConfig().apply {
                    dataSource = copy
                    maximumPoolSize = POOL_SIZE
                    minimumIdle = 0
                    poolName = "TestDb"
                },
                unspecifiedStrings = false, // the template copy already carries stringtype=unspecified
                autoCommit = true, // the engine's contract (SQLDelight's driver refuses false); production sets it too
            ),
        )

    /** Pooled connections to this test's database (`stringtype=unspecified`), for raw JDBC checks. */
    override val dataSource: DataSource get() = pool

    /** The engine every repository and transactor of the test runs on. */
    override val engine: DatabaseEngine =
        try {
            PostgresEngine(pool)
        } catch (e: Exception) {
            pool.close()
            EmbeddedPostgresServer.dropDatabase(copy)
            throw e
        }

    override fun close() {
        try {
            runCatching { engine.close() }
            pool.close()
        } finally {
            EmbeddedPostgresServer.dropDatabase(copy)
        }
    }

    private companion object {
        const val POOL_SIZE = 4
    }
}
