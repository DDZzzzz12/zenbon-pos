package org.example.project.testutils.seed

import com.zaxxer.hikari.HikariDataSource
import org.example.project.db.DatabaseEngine
import org.example.project.testutils.TestDatabase
import org.example.project.testutils.TestDb
import org.example.project.testutils.TestDbHandle

/**
 * One test's own `TestDb` database with its fixtures ([seed]) and reads ([sql]), the boot defaults seeded first unless
 * `bootDefaults` is false (step 5, decision D4). [close] closes the fixtures' Koin, then the handle (which drops the
 * database). A test with an app uses [testDbApp], which opens and closes one around `testApp`; a test that builds a
 * service by hand opens one in `@BeforeEach` and takes its repositories from [TestSeed.repository].
 *
 * The database is embedded Postgres unless the run sets `pos.test.engine=sqlite` ([org.example.project.testutils.TestEngines]):
 * then it is an installation SQLite file. Only `:pos-server:sqliteRaceTest` (the ecr race classes) and the golden leg
 * set it; every other run is on Postgres.
 */
class TestDbScope private constructor(
    val db: TestDatabase,
) : AutoCloseable {
    val engine: DatabaseEngine get() = db.engine

    /** The Hikari pool behind a Postgres database, for the routes that use raw JDBC; null on SQLite. */
    val pool: HikariDataSource? get() = (db as? TestDbHandle)?.pool

    /** The Postgres handle, for a test whose locks or side connections exist only on Postgres; fails on SQLite. */
    val postgres: TestDbHandle get() = db as? TestDbHandle ?: error("this test needs Postgres, the run is on ${db.engine}")
    val seed: TestSeed = TestSeed(db.engine)
    val sql: TestSql = TestSql(db.dataSource)

    override fun close() {
        try {
            seed.close()
        } finally {
            db.close()
        }
    }

    companion object {
        fun open(bootDefaults: Boolean = true): TestDbScope {
            val scope = TestDbScope(TestDb.newEngineDatabase())
            try {
                if (bootDefaults) BootDefaults.seed(scope.engine)
            } catch (e: Throwable) {
                scope.close()
                throw e
            }
            return scope
        }
    }
}
