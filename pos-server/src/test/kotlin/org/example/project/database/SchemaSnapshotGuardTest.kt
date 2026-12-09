package org.example.project.database

import org.example.project.db.testing.EmbeddedPostgresServer
import org.example.project.testutils.SourceRoots
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import java.io.File
import kotlin.test.assertEquals
import kotlin.test.fail

/**
 * The drift check's reference (`postgres-baseline.schema.txt`) must equal a fresh dump of baseline + `baselineAtLatest`,
 * so a migration that edits the baseline without regenerating the snapshot fails here. Regenerate with
 * `REGENERATE_BASELINE_SNAPSHOT=true ./gradlew :pos-server:postgresTest --tests '*SchemaSnapshotGuardTest*'`; the run
 * fails on purpose after writing, rerun without the flag.
 */
@Tag("postgres")
@DisplayName("The schema snapshot equals a fresh install's dump")
class SchemaSnapshotGuardTest {
    private val snapshotFile: File get() = File(SourceRoots.repoRoot, "platform/server/src/main/resources/${SchemaDriftCheck.RESOURCE}")

    private fun freshDump(): List<String> {
        val db = EmbeddedPostgresServer.newDatabase()
        PostgresBaseline.apply(db)
        FlywayConfig.baselineAtLatest(db)
        return SchemaFingerprint.lines(db)
    }

    @Test
    @DisplayName("snapshot lines and version match a fresh dump")
    fun snapshotEqualsFreshDump() {
        val fresh = freshDump()
        if (System.getenv("REGENERATE_BASELINE_SNAPSHOT") == "true") {
            snapshotFile.parentFile.mkdirs()
            snapshotFile.writeText(SchemaDriftCheck.snapshotFileText(PostgresBaseline.version(), fresh))
            fail("snapshot regenerated at ${snapshotFile.path}; rerun without REGENERATE_BASELINE_SNAPSHOT")
        }
        assertEquals(PostgresBaseline.version(), PostgresBaseline.versionOf(SchemaDriftCheck.snapshotText()), "snapshot schema version")
        val snapshot = SchemaDriftCheck.snapshotLines()
        assertEquals(
            emptyList(),
            (snapshot - fresh.toSet()).map { "snapshot only: $it" } + (fresh - snapshot.toSet()).map { "fresh only: $it" },
            "the snapshot is stale: regenerate it (REGENERATE_BASELINE_SNAPSHOT=true)",
        )
        assertEquals(fresh.size, snapshot.size)
    }
}
