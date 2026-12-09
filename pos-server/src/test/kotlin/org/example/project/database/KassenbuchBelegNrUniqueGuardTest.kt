package org.example.project.database

import org.example.project.testutils.PostgresTestDatabase
import org.flywaydb.core.Flyway
import org.flywaydb.core.api.MigrationVersion
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import java.io.File
import java.sql.Connection
import java.sql.SQLException
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * Follow-up 11: the migration that makes (cash_book_id, beleg_nr) unique counts duplicates first and refuses with a
 * readable message instead of failing on the index, and it never renumbers a receipt. Modelled on
 * [BusinessPartnerBackfillGuardTest]: the chain is stopped one migration short of the guard, a duplicate is planted,
 * and the guard runs for real. The guard's migration is found by the text it raises, not by its version number.
 */
@Tag("postgres")
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
@DisplayName("kassenbuch_header Beleg-Nr unique index guard — real PostgreSQL (zonky)")
class KassenbuchBelegNrUniqueGuardTest {
    private val migrationLocation = "classpath:db/migration"

    private lateinit var pg: PostgresTestDatabase
    private lateinit var guardVersion: MigrationVersion
    private lateinit var versionBelowGuard: MigrationVersion
    private lateinit var maxVersion: MigrationVersion

    @BeforeAll
    fun start() {
        pg = PostgresTestDatabase.start()
        val onDisk = onDiskMigrations()
        val carriers = onDisk.filterValues { GUARD_SENTINEL in it }.keys
        assertEquals(1, carriers.size, "exactly one migration must carry the Beleg-Nr guard; found ${carriers.map { "V${it.version}" }}")
        guardVersion = carriers.single()
        versionBelowGuard = checkNotNull(onDisk.keys.filter { it < guardVersion }.maxOrNull())
        // V142 refuses the seeded base's deliberate duplicates (MigrationChainTest.LAST_ON_SEEDED_BASE).
        maxVersion = MigrationChainTest.LAST_ON_SEEDED_BASE
    }

    @AfterAll
    fun stop() {
        if (::pg.isInitialized) pg.close()
    }

    @Test
    @DisplayName("A duplicate Beleg-Nr in one cash book stops the update with a readable message and changes nothing")
    fun aDuplicateStopsTheUpdate() {
        migrateToVersionBelowGuard()
        pg.dataSource.connection.use { c ->
            seed(c, cashBookId = 1, "2026-10-0007")
            seed(c, cashBookId = 1, "2026-10-0007")
            seed(c, cashBookId = 1, "2026-10-0008")
        }

        val failure = assertFailsWith<Exception> { flyway(maxVersion).migrate() }
        val message = flattenedMessages(failure)

        assertContains(message, "1 Belegnummer(n) kommen in derselben Kasse mehrfach vor", message = message)
        assertContains(message, "1/2026-10-0007 x2", message = "the message names the pair and its count: $message")
        assertFalse("2026-10-0008" in message, "a unique number is not listed: $message")
        assertContains(message, "Bitte den Support kontaktieren", message = message)
        pg.dataSource.connection.use { c ->
            assertEquals(
                // SEED-0001 is the base's own header (MigrationChainTest.seedPreV78State).
                listOf("SEED-0001", "2026-10-0007", "2026-10-0007", "2026-10-0008"),
                c.list("SELECT beleg_nr FROM kassenbuch_header ORDER BY id"),
                "no receipt is renumbered",
            )
            assertTrue(c.list("SELECT indexname FROM pg_indexes WHERE indexname = '$INDEX'").isEmpty(), "no index is created")
            assertTrue(
                c.list("SELECT version FROM flyway_schema_history WHERE version = '${guardVersion.version}' AND success").isEmpty(),
                "the refused migration is not recorded as applied",
            )
        }
    }

    @Test
    @DisplayName("The same Beleg-Nr in two cash books passes, and the index then refuses a new duplicate")
    fun distinctBooksPassAndTheIndexHolds() {
        migrateToVersionBelowGuard()
        pg.dataSource.connection.use { c ->
            seed(c, cashBookId = 1, "2026-10-0007")
            seed(c, cashBookId = 2, "2026-10-0007")
        }

        val result = flyway(maxVersion).migrate()

        assertTrue(result.success)
        assertTrue(guardVersion.version in result.migrations.mapNotNull { it.version }, "the guard must have executed")
        pg.dataSource.connection.use { c ->
            assertEquals(listOf(INDEX), c.list("SELECT indexname FROM pg_indexes WHERE indexname = '$INDEX'"))
            assertFailsWith<SQLException> { seed(c, cashBookId = 2, "2026-10-0007") }
        }
    }

    /**
     * A kassenbuch_header row of the hand-seeded base ([MigrationChainTest.seedPreV78State]: shop, cash book and
     * Beleg-Nr; the rest has defaults), foreign keys switched off for the session: the guard reads
     * (cash_book_id, beleg_nr) alone, and the rows they would reference are not what is under test.
     */
    private fun seed(
        c: Connection,
        cashBookId: Long,
        belegNr: String,
    ) {
        c.createStatement().use { st ->
            st.execute("SET session_replication_role = replica")
            try {
                st.execute(
                    "INSERT INTO kassenbuch_header (shop_id, cash_book_id, beleg_nr, created_at) " +
                        "VALUES (1, $cashBookId, '$belegNr', TIMESTAMP '2026-10-01 09:00:00')",
                )
            } finally {
                st.execute("SET session_replication_role = DEFAULT")
            }
        }
    }

    private fun Connection.list(sql: String): List<String> =
        createStatement().use { st ->
            st.executeQuery(sql).use { rs -> buildList { while (rs.next()) add(rs.getString(1)) } }
        }

    private fun flattenedMessages(t: Throwable): String =
        generateSequence(t as Throwable?) { current -> current.cause?.takeIf { it !== current } }
            .mapNotNull { it.message }
            .joinToString("\n")

    private fun migrateToVersionBelowGuard() {
        pg.dataSource.connection.use { c ->
            c.autoCommit = true
            c.createStatement().use { st ->
                st.execute("DROP SCHEMA public CASCADE")
                st.execute("CREATE SCHEMA public")
            }
        }
        pg.dataSource.connection.use { MigrationChainTest.seedPreV78State(it) }
        val result = flyway(versionBelowGuard).migrate()
        check(result.success) { "could not reach V${versionBelowGuard.version}" }
    }

    private fun flyway(target: MigrationVersion): Flyway =
        Flyway
            .configure()
            .dataSource(pg.dataSource)
            .locations(migrationLocation)
            .baselineOnMigrate(true)
            .baselineVersion("77")
            .baselineDescription("pre-fiscal base (hand-seeded fiscal tables)")
            .target(target)
            .validateMigrationNaming(true)
            .load()

    private fun onDiskMigrations(): Map<MigrationVersion, String> {
        val dir = checkNotNull(javaClass.classLoader.getResource("db/migration")) { "db/migration not on the test classpath" }
        val scripts = checkNotNull(File(dir.toURI()).listFiles { f: File -> f.name.startsWith("V") && f.name.endsWith(".sql") })
        return scripts.associate { file ->
            val version = checkNotNull(VERSION_PREFIX.find(file.name)?.groupValues?.get(1)) { "cannot read a version out of ${file.name}" }
            MigrationVersion.fromVersion(version) to file.readText()
        }
    }

    private companion object {
        const val GUARD_SENTINEL = "Belegnummer(n) kommen in derselben Kasse mehrfach vor"
        const val INDEX = "uq_kassenbuch_header_cash_book_beleg_nr"
        val VERSION_PREFIX = Regex("^V(\\d+(?:\\.\\d+)*)__")
    }
}
