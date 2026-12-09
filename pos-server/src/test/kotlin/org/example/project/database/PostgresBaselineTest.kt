package org.example.project.database

import org.example.project.db.testing.EmbeddedPostgresServer
import org.example.project.testutils.SchemaDump
import org.example.project.testutils.Snapshots
import org.example.project.testutils.SourceRoots
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test
import java.io.File
import javax.sql.DataSource
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * Keeps `db/baseline/postgres-baseline.sql` (D2) equal to a fresh install, two ways. (A third, "it is what the Exposed boot
 * sends to an empty database", was retired with the Exposed boot in step 5 S6; from then on the file is edited by hand next
 * to each migration.)
 * - applied to an empty database and followed by `FlywayConfig.baselineAtLatest`, it gives exactly the pinned
 *   fresh-install schema (`fresh-install-schema.pg.snapshot.txt`, `fresh-install-foreign-keys.pg.snapshot.txt`);
 * - the previous baseline (`postgres-baseline-previous.sql`, which a regeneration at a higher version replaces with the
 *   old baseline) plus the migrations above its version gives the same schema as the baseline. At version 141, the first
 *   baseline, the predecessor is a copy of it, so the test runs (no migration may sit above 141) and never falls back.
 *
 * `PostgresBaselineVersionTest` pins the header to `DatabaseSchemaVersion.CURRENT`, so a new migration cannot land
 * without an updated baseline. A migration that raises the version first copies the current baseline over
 * `postgres-baseline-previous.sql`, then edits the baseline by hand and bumps its header (the generator that recorded
 * the Exposed boot was deleted with it in step 5 S6).
 *
 * Untagged, so it runs in the default `:pos-server:test`: the area parity tests read their production shape from this
 * file, and the check that the file still equals a fresh install must run wherever they do.
 */
@DisplayName("PostgreSQL fresh-install baseline")
class PostgresBaselineTest {
    @Test
    fun `the baseline builds the pinned fresh install schema`() {
        val db = baselineDatabase()
        Snapshots.assertMatches("fresh-install-schema.pg.snapshot.txt", schemaOf(db))
        Snapshots.assertMatches("fresh-install-foreign-keys.pg.snapshot.txt", db.connection.use { SchemaDump.foreignKeys(it) })
    }

    @Test
    fun `the previous baseline plus the newer migrations builds the baseline`() {
        // Read from the source tree: a regeneration rewrites it after the test resources were copied.
        val previousFile = File(SourceRoots.repoRoot, "pos-server/src/test/resources/db/baseline/postgres-baseline-previous.sql")
        assertTrue(previousFile.isFile, "${previousFile.path} is missing; it is the start of the baseline chain")
        val previous = previousFile.readText()
        val previousVersion = PostgresBaseline.versionOf(previous)
        assertTrue(previousVersion <= PostgresBaseline.version(), "the previous baseline is newer than the baseline")
        val migrated = EmbeddedPostgresServer.newDatabase()
        PostgresBaseline.applyText(migrated, previous)
        FlywayConfig.migrateFromBaseline(migrated, previousVersion.toString())

        assertEquals(
            schemaOf(baselineDatabase()) + foreignKeysOf(baselineDatabase()),
            schemaOf(migrated) + foreignKeysOf(migrated),
            "baseline $previousVersion plus the migrations above it differs from the baseline ${PostgresBaseline.version()}",
        )
    }

    private fun baselineDatabase(): DataSource =
        EmbeddedPostgresServer.newDatabase().also {
            PostgresBaseline.apply(it)
            FlywayConfig.baselineAtLatest(it)
        }

    private fun schemaOf(db: DataSource): List<String> = db.connection.use { SchemaDump.postgresConstraints(it) + SchemaDump.columnsAndIndexes(it) }

    private fun foreignKeysOf(db: DataSource): List<String> = db.connection.use { SchemaDump.foreignKeys(it) }
}
