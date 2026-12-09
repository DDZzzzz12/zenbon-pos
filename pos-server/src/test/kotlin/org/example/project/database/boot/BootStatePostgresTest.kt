package org.example.project.database.boot

import com.zaxxer.hikari.HikariConfig
import org.example.project.database.DatabaseFactory
import org.example.project.database.DatabaseSchemaVersion
import org.example.project.database.DriftReportHolder
import org.example.project.database.FlywayConfig
import org.example.project.database.PostgresBaseline
import org.example.project.database.SchemaDriftCheck
import org.example.project.database.SchemaFingerprint
import org.example.project.features.backup.data.service.RestoreStaging
import org.example.project.infrastructure.plugins.initDB
import org.example.project.testutils.PostgresTestDatabase
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import org.postgresql.ds.PGSimpleDataSource
import javax.sql.DataSource
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * The step 5 S6 boot switch (T8) on real PostgreSQL: the four boot states (fresh, existing, adopt, refuse), the order
 * of schema and seeds, the crash window between the baseline and Flyway's baseline row, idempotence, the pool's
 * `stringtype` refusal and the shutdown. Every test boots through the real `initDB`.
 */
@Tag("postgres")
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
@DisplayName("initDB boot states (real PostgreSQL)")
class BootStatePostgresTest {
    private lateinit var pg: PostgresTestDatabase

    @BeforeAll
    fun start() {
        pg = PostgresTestDatabase.start()
    }

    @AfterAll
    fun stop() {
        pg.close()
    }

    @BeforeEach
    fun clean() {
        DatabaseFactory.close()
        DriftReportHolder.clear()
    }

    @AfterEach
    fun closeFactory() = DatabaseFactory.close()

    private fun raw(config: HikariConfig): DataSource =
        PGSimpleDataSource().apply {
            setUrl(config.jdbcUrl)
            user = "postgres"
            password = "postgres"
        }

    private fun execute(
        db: DataSource,
        sql: String,
    ) = db.connection.use { c -> c.createStatement().use { it.execute(sql) } }

    private fun long(
        db: DataSource,
        sql: String,
    ): Long =
        db.connection.use { c ->
            c.createStatement().use { st ->
                st.executeQuery(sql).use { rs ->
                    rs.next()
                    rs.getLong(1)
                }
            }
        }

    private fun historyRows(db: DataSource): List<String> =
        db.connection.use { c ->
            c.createStatement().use { st ->
                st.executeQuery("SELECT type || ':' || coalesce(version, '') FROM flyway_schema_history ORDER BY installed_rank").use { rs ->
                    buildList { while (rs.next()) add(rs.getString(1)) }
                }
            }
        }

    private fun tableExists(
        db: DataSource,
        name: String,
    ): Boolean = long(db, "SELECT count(*) FROM information_schema.tables WHERE table_schema = 'public' AND table_name = '$name'") == 1L

    private fun seedCounts(db: DataSource): List<Long> =
        listOf("location_types", "permission_group", "cash_book", "employees", "changelog_release").map { long(db, "SELECT count(*) FROM $it") }

    private fun driftOf(db: DataSource) = SchemaDriftCheck.diff(SchemaDriftCheck.snapshotLines(), SchemaFingerprint.lines(db))

    private fun upgradedV76Database(config: HikariConfig): DataSource {
        val db = raw(config)
        val base =
            checkNotNull(javaClass.classLoader.getResourceAsStream("db/restore-base/base_schema_v76.sql")) { "base schema missing" }
                .use { it.readBytes().decodeToString() }
        execute(db, base)
        val migrated = FlywayConfig.migrateFromBaseline(db, RestoreStaging.BASE_VERSION.toString())
        check(migrated.success && migrated.migrationsExecuted > 0) { "the chain did not run" }
        return db
    }

    @Test
    @DisplayName("fresh install: baseline, one Flyway baseline row at the current version, seeds, zero drift, no drift line")
    fun freshInstall() {
        val config = pg.freshDatabaseConfig()
        val db = raw(config)
        assertEquals(BootState.Fresh, BootState.of(db))

        initDB(config, runMigrations = true)

        assertEquals(listOf("BASELINE:${DatabaseSchemaVersion.CURRENT}"), historyRows(db))
        assertEquals(5L, long(db, "SELECT count(*) FROM location_types"))
        assertTrue(long(db, "SELECT count(*) FROM permission_group") > 0)
        assertTrue(long(db, "SELECT count(*) FROM changelog_release") > 0)
        assertTrue(driftOf(db).isClean, driftOf(db).differences.joinToString("\n") { it.text() })
        assertNull(DriftReportHolder.current(), "a fresh install does not run the drift check")
        assertTrue(DatabaseFactory.isInitialized())
    }

    @Test
    @DisplayName("fresh install without Flyway (runMigrations = false): schema and seeds, no history")
    fun freshInstallWithoutFlyway() {
        val config = pg.freshDatabaseConfig()
        val db = raw(config)

        initDB(config, runMigrations = false)

        assertFalse(tableExists(db, "flyway_schema_history"))
        assertEquals(5L, long(db, "SELECT count(*) FROM location_types"))
        assertTrue(driftOf(db).isClean)
    }

    @Test
    @DisplayName("second boot is idempotent: Existing, no Flyway work, seeds unchanged, clean drift report")
    fun secondBoot() {
        val config = pg.freshDatabaseConfig()
        val db = raw(config)
        initDB(config, runMigrations = true)
        val seeds = seedCounts(db)
        val history = historyRows(db)
        DatabaseFactory.close()
        assertEquals(BootState.Existing, BootState.of(db))

        initDB(config, runMigrations = true)

        assertEquals(history, historyRows(db))
        assertEquals(seeds, seedCounts(db))
        assertEquals("Schema drift: 0", assertNotNull(DriftReportHolder.current()).healthLine())
    }

    @Test
    @DisplayName("existing install (v76 base + chain): no repair, the drift is reported and the seeds run")
    fun existingInstallIsNotRepaired() {
        val config = pg.freshDatabaseConfig()
        val db = upgradedV76Database(config)
        assertEquals(BootState.Existing, BootState.of(db))
        val index =
            db.connection.use { c ->
                c.createStatement().use { st ->
                    st
                        .executeQuery(
                            "SELECT indexname FROM pg_indexes WHERE schemaname = 'public' " +
                                "AND indexname NOT IN (SELECT conname FROM pg_constraint) ORDER BY indexname LIMIT 1",
                        ).use { rs ->
                            rs.next()
                            rs.getString(1)
                        }
                }
            }
        execute(db, "DROP INDEX $index")

        initDB(config, runMigrations = true)

        val report = assertNotNull(DriftReportHolder.current())
        assertEquals(listOf(index), report.differences.map { it.subject }, "the dropped index is reported, nothing else")
        assertEquals(0L, long(db, "SELECT count(*) FROM pg_indexes WHERE indexname = '$index'"), "the server must not recreate it")
        assertEquals(5L, long(db, "SELECT count(*) FROM location_types"))
    }

    @Test
    @DisplayName("tables equal to the baseline and no history: adopt (Flyway baseline row only), seeds run")
    fun adopt() {
        val config = pg.freshDatabaseConfig()
        val db = raw(config)
        PostgresBaseline.apply(db)
        assertEquals(BootState.Adopt, BootState.of(db))

        initDB(config, runMigrations = true)

        assertEquals(listOf("BASELINE:${DatabaseSchemaVersion.CURRENT}"), historyRows(db))
        assertTrue(driftOf(db).isClean)
        assertEquals(5L, long(db, "SELECT count(*) FROM location_types"))
        assertTrue(assertNotNull(DriftReportHolder.current()).isClean)
    }

    @Test
    @DisplayName("crash window: baseline committed, Flyway baseline row never written; the next boot finishes it")
    fun crashBetweenBaselineAndFlywayBaseline() {
        val config = pg.freshDatabaseConfig()
        val db = raw(config)
        // What a boot that died right after PostgresBaseline.apply leaves behind: tables, no history, no seeds.
        PostgresBaseline.apply(db)
        assertEquals(0L, long(db, "SELECT count(*) FROM location_types"))

        initDB(config, runMigrations = true)

        assertEquals(listOf("BASELINE:${DatabaseSchemaVersion.CURRENT}"), historyRows(db))
        assertEquals(5L, long(db, "SELECT count(*) FROM location_types"))
        DatabaseFactory.close()
        initDB(config, runMigrations = true)
        assertEquals(listOf("BASELINE:${DatabaseSchemaVersion.CURRENT}"), historyRows(db), "and a further boot changes nothing")
    }

    @Test
    @DisplayName("tables with an empty Flyway history table (died inside Flyway's baseline) are adopted, not migrated from zero")
    fun crashInsideFlywayBaseline() {
        val config = pg.freshDatabaseConfig()
        val db = raw(config)
        PostgresBaseline.apply(db)
        execute(
            db,
            "CREATE TABLE flyway_schema_history (installed_rank int NOT NULL PRIMARY KEY, version varchar(50), " +
                "description varchar(200) NOT NULL, type varchar(20) NOT NULL, script varchar(1000) NOT NULL, checksum int, " +
                "installed_by varchar(100) NOT NULL, installed_on timestamp NOT NULL DEFAULT now(), execution_time int NOT NULL, " +
                "success boolean NOT NULL)",
        )
        assertEquals(BootState.Adopt, BootState.of(db))

        initDB(config, runMigrations = true)

        assertEquals(listOf("BASELINE:${DatabaseSchemaVersion.CURRENT}"), historyRows(db))
        assertEquals(5L, long(db, "SELECT count(*) FROM location_types"))
    }

    @Test
    @DisplayName("tables, no history, one difference: refuse with the one message; nothing is written, no pool stays open")
    fun refuse() {
        val config = pg.freshDatabaseConfig()
        val db = raw(config)
        PostgresBaseline.apply(db)
        execute(db, "ALTER TABLE cost_center ADD COLUMN drift_probe text")

        val refused = assertFailsWith<StartupRefused> { initDB(config, runMigrations = true) }

        assertEquals(listOf("extra column: cost_center.drift_probe (extra)"), refused.differences)
        assertEquals(SchemaRefusalMessage.render(refused.differences), refused.message)
        assertTrue(refused.message!!.contains("cost_center.drift_probe"))
        assertFalse(DatabaseFactory.isInitialized(), "a refused boot must not leave an initialised factory behind")
        assertFalse(tableExists(db, "flyway_schema_history"), "refusing writes nothing")
        assertEquals(0L, long(db, "SELECT count(*) FROM location_types"), "and seeds nothing")
    }

    @Test
    @DisplayName("a history table without any other table is refused")
    fun refuseHistoryOnly() {
        val config = pg.freshDatabaseConfig()
        val db = raw(config)
        execute(db, "CREATE TABLE flyway_schema_history (installed_rank int)")
        assertTrue(BootState.of(db) is BootState.Refuse)

        assertFailsWith<StartupRefused> { initDB(config, runMigrations = true) }
        assertFalse(DatabaseFactory.isInitialized())
    }

    @Test
    @DisplayName("the refusal message lists at most ten differences and counts the rest")
    fun refusalMessageIsBounded() {
        val text = SchemaRefusalMessage.render((1..13).map { "extra column: t.c$it (extra)" })
        assertTrue(text.contains("13"), text)
        assertTrue(text.contains("t.c10") && !text.contains("t.c11"), text)
        assertTrue(text.contains("3 weitere"), text)
    }

    @Test
    @DisplayName("a URL-borne stringtype=varchar is refused by the engine, the pool is closed and the database is untouched")
    fun stringtypeRefusal() {
        val base = pg.freshDatabaseConfig()
        val db = raw(base)
        val config =
            HikariConfig().apply {
                jdbcUrl = "${base.jdbcUrl}&stringtype=varchar"
                username = "postgres"
                password = "postgres"
                maximumPoolSize = 2
            }

        val error = assertFailsWith<IllegalArgumentException> { initDB(config, runMigrations = true) }

        assertTrue("stringtype=unspecified" in error.message!!, error.message)
        assertFalse(DatabaseFactory.isInitialized())
        assertEquals(0L, long(db, "SELECT count(*) FROM information_schema.tables WHERE table_schema = 'public'"))
    }

    @Test
    @DisplayName("the production pool is auto-commit with stringtype=unspecified, and close() closes engine and pool")
    fun poolAndShutdown() {
        val config = pg.freshDatabaseConfig().apply { isAutoCommit = false }
        initDB(config, runMigrations = true)
        val pool = DatabaseFactory.getDataSource()

        assertTrue(pool.isAutoCommit, "the engine requires auto-commit true, whatever the configuration says")
        assertEquals("unspecified", pool.dataSourceProperties["stringtype"])
        assertNotNull(DatabaseFactory.engine())

        DatabaseFactory.close()

        assertTrue(pool.isClosed)
        assertFalse(DatabaseFactory.isInitialized())
        assertFailsWith<IllegalStateException> { DatabaseFactory.engine() }
        DatabaseFactory.close()
    }
}
