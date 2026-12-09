package org.example.project.database

import org.example.project.features.backup.data.service.RestoreRepairs
import org.junit.jupiter.api.Test
import java.io.File
import kotlin.test.assertEquals
import kotlin.test.assertNotNull

/**
 * A restore loads a backup older than this build straight into the current schema: a migration's data step
 * (INSERT/UPDATE/DELETE on existing rows) newer than the backup never runs on its rows. Every such migration after
 * V90 (the oldest released schema a backup is loaded directly from; V76 and older are staged and run the whole
 * chain) must therefore be replayed on restore: by a version-gated `RestoreRepairs` step, or by the boot reconcile
 * `BootReconcilePostRestoreHook` runs. A new migration with a data step fails here until it is declared below and
 * its replay exists.
 */
class MigrationDataStepCoverageTest {
    private enum class Replay { GATED_REPAIR, BOOT_RECONCILE, LEGACY_REPAIR }

    /** What replays each post-V90 data step. Release markers are replayed by the boot reconcile (`seedReleaseNotes`). */
    private val replays: Map<Int, Replay> =
        mapOf(
            RestoreRepairs.UNBIND_INACTIVE_CHOICE_GROUPS to Replay.GATED_REPAIR,
            95 to Replay.BOOT_RECONCILE, // issue_report_settings row (created on first use) and the ADMIN/MANAGER grants
            130 to Replay.BOOT_RECONCILE, // CASHIER loses DOCUMENT_READ / VOUCHER_REPORT
            131 to Replay.LEGACY_REPAIR, // RestoreRepairs.repairSystemFlags
            RestoreRepairs.REVIEW_CANCELLED_ORIGINALS to Replay.GATED_REPAIR,
            RestoreRepairs.CLOSE_FAILED_LATE_SIGNINGS to Replay.GATED_REPAIR,
        )

    @Test
    fun `every post-V90 data-step migration has a restore replay`() {
        val dir = assertNotNull(javaClass.classLoader.getResource("db/migration"))
        val withDataSteps =
            File(dir.toURI())
                .listFiles()
                .orEmpty()
                .mapNotNull { file -> Regex("""^V(\d+)__(.*)\.sql$""").find(file.name)?.let { Triple(it.groupValues[1].toInt(), it.groupValues[2], file) } }
                .filter { (version, name, _) -> version > 90 && !name.startsWith("release_") }
                .filter { (_, _, file) -> hasDataStep(file.readText()) }
                .map { it.first }
                .sorted()
        assertEquals(
            replays.keys.sorted(),
            withDataSteps,
            "A migration with a data step needs a restore replay (RestoreRepairs gated by archive version, or the boot " +
                "reconcile) and an entry in MigrationDataStepCoverageTest.replays",
        )
    }

    private fun hasDataStep(sql: String): Boolean {
        val code = sql.lineSequence().map { it.substringBefore("--") }.joinToString("\n")
        return Regex("""\b(INSERT\s+INTO|UPDATE\s+\w+\s+SET|DELETE\s+FROM)\b""", RegexOption.IGNORE_CASE).containsMatchIn(code)
    }
}
