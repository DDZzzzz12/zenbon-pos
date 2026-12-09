package org.example.project.database

import org.example.project.db.testing.EmbeddedPostgresServer
import org.example.project.testutils.Snapshots
import org.example.project.testutils.seed.boot.FreshInstallRows
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test

/**
 * Keeps the new fresh-install boot (baseline + `baselineAtLatest` + `BootSeeds.bootstrapInitialData(engine)`) equal
 * to `fresh-install-seed-rows.snapshot.txt`: every seed row (location types, permission groups and their capabilities,
 * cash books, the terminal-device employee, release notes, `flyway_schema_history`, the bank account), the sequences'
 * last values and the row counts of all other tables, for an empty install and for one with a shop. The snapshot was
 * recorded from the new boot after `FreshInstallSeedOracleTest` proved it equal to the old Exposed boot; the schema
 * itself is pinned by the `fresh-install-*.pg.snapshot.txt` files. A migration that adds or changes a seed row changes
 * this file on purpose: re-record with `RECORD_SNAPSHOTS=true` and say so in the commit.
 */
@Tag("postgres")
@DisplayName("Fresh install seed rows")
class FreshInstallSeedRowsTest {
    @Test
    fun `the new boot leaves exactly the recorded rows`() {
        val empty = EmbeddedPostgresServer.newDatabase().also { FreshInstallRows.buildNew(it) }
        val secondBoot = EmbeddedPostgresServer.newDatabase().also { FreshInstallRows.buildNew(it, shopBetweenBoots = true) }
        val shopFirst = EmbeddedPostgresServer.newDatabase().also { FreshInstallRows.buildNew(it, shopBeforeSeeds = true) }
        val lines =
            listOf("== empty install ==") + FreshInstallRows.dumpData(empty) +
                "== one shop, seeded by a second boot ==" + FreshInstallRows.dumpData(secondBoot) +
                "== one shop before the first seeds ==" + FreshInstallRows.dumpData(shopFirst)
        Snapshots.assertMatches("fresh-install-seed-rows.snapshot.txt", lines)
    }
}
