package org.example.project.testutils

import org.example.project.database.FlywayConfig
import org.example.project.database.PostgresBaseline
import org.example.project.db.EngineKind
import org.example.project.db.testing.EmbeddedPostgresServer

/**
 * The host test database on embedded Postgres (step 5, decision D1). No Exposed or H2: one embedded server per test JVM, one template database per JVM built
 * from the fresh-install baseline plus `FlywayConfig.baselineAtLatest` (exactly a fresh install's schema), and a copy
 * of it per test.
 *
 * The template holds the schema only, not the boot seeds (`BootSeeds.bootstrapInitialData`: location types,
 * system permission groups, the fiscal cash book, the terminal-device employee, release notes); a test that needs one
 * creates it through the repositories.
 *
 * ```
 * private lateinit var db: TestDbHandle
 * @BeforeEach fun setUp() { db = TestDb.newDatabase() }
 * @AfterEach fun tearDown() { db.close() }
 * ```
 */
object TestDb {
    private const val TEMPLATE = "fresh_install"

    /** A new database of the fresh-install shape, for this test alone. Close it when the test ends. */
    fun newDatabase(): TestDbHandle =
        TestDbHandle(
            EmbeddedPostgresServer.newDatabaseFromTemplate(TEMPLATE) { template ->
                PostgresBaseline.apply(template)
                FlywayConfig.baselineAtLatest(template)
            },
        )

    /**
     * A database on the run's engine: the Postgres handle, or an installation SQLite file when the run sets
     * `pos.test.engine=sqlite` ([TestEngines]). `TestDbScope` (so every `testDbApp`) opens its database here.
     */
    fun newEngineDatabase(): TestDatabase =
        when (TestEngines.current) {
            EngineKind.SQLITE -> SqliteTestDbHandle.open()
            EngineKind.POSTGRES -> newDatabase()
        }

    /** The database of a fiscal-golden test: [newEngineDatabase]. */
    fun newGoldenDatabase(): TestDatabase = newEngineDatabase()
}
