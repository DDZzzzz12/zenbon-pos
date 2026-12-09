package org.example.project.database

import org.example.project.testutils.SourceRoots
import org.junit.jupiter.api.Test
import java.io.File
import kotlin.test.assertTrue

/**
 * An advisory lock is taken only through `DatabaseEngine.writeLock` with a key from one of the locks objects
 * (`PlatformLocks`, `EcrLocks`, `FiscalLocks`, `AccountingLocks`), never as SQL text in a feature. A raw
 * `SELECT pg_advisory_xact_lock(<n>)` is how the fiscal cash-ledger lock once sat on id 1, outside every area's
 * range, and how two writers could end up taking different ids for the same ledger.
 *
 * Only `platform/db` (the engine's `PostgresWriteLock`) may spell the function in a string. In Kotlin, KDoc and
 * comments are deliberately not scanned: they name the function to explain the lock, which is harmless. `.sq`,
 * `.sqm` and `.sql` files are scanned whole.
 */
class NoRawAdvisoryLockLiteralTest {
    @Test
    fun `no main source outside platform db spells an advisory lock in a string`() {
        val files = mainKotlinFiles()
        SourceRoots.requireScanned("NoRawAdvisoryLockLiteralTest", files.size, MIN_SCANNED_FILES)

        val offenders =
            files.flatMap { file ->
                file.readLines().mapIndexedNotNull { index, line ->
                    if (STRING_LITERAL_WITH_ADVISORY_LOCK.containsMatchIn(line)) {
                        "${file.relativeTo(SourceRoots.repoRoot).invariantSeparatorsPath}:${index + 1}"
                    } else {
                        null
                    }
                }
            }

        assertTrue(
            offenders.isEmpty(),
            "take an advisory lock through engine.writeLock.lock(<LocksObject>.KEY), never as SQL text:\n" +
                offenders.joinToString("\n"),
        )
    }

    /**
     * Shared queries, Flyway migrations and SQLDelight migrations are SQL text too: a `.sq`, `.sqm` or `.sql` file
     * outside `platform/db` must not take an advisory lock either (a lock belongs in a service, through the engine).
     */
    @Test
    fun `no sql file outside platform db takes an advisory lock`() {
        val files = repoFiles { it.extension in SQL_EXTENSIONS }
        SourceRoots.requireScanned("NoRawAdvisoryLockLiteralTest (sql)", files.size, MIN_SCANNED_SQL_FILES)

        val offenders =
            files.flatMap { file ->
                file.readLines().mapIndexedNotNull { index, line ->
                    if (ADVISORY_LOCK.containsMatchIn(line)) "${file.relativeTo(SourceRoots.repoRoot).invariantSeparatorsPath}:${index + 1}" else null
                }
            }

        assertTrue(offenders.isEmpty(), "take an advisory lock in a service through engine.writeLock, never in SQL:\n" + offenders.joinToString("\n"))
    }

    /** Every `.kt` under a `src/main` or `src/<x>Main` source set of the repository, minus the skipped trees. */
    private fun mainKotlinFiles(): List<File> = repoFiles { it.extension == "kt" && MAIN_SOURCE_SET.containsMatchIn(it.invariantSeparatorsPath) }

    /** Every file of the repository matching [include], minus the skipped trees. */
    private fun repoFiles(include: (File) -> Boolean): List<File> {
        val root = SourceRoots.repoRoot
        return root
            .walkTopDown()
            .onEnter { dir -> dir == root || dir.relativeTo(root).invariantSeparatorsPath !in SKIPPED_DIRS && dir.name !in SKIPPED_NAMES }
            .filter { it.isFile && include(it) }
            .toList()
    }

    private companion object {
        /** A `"` before `pg_advisory` on the same line with no `"` in between: the function inside a string literal. */
        val STRING_LITERAL_WITH_ADVISORY_LOCK = Regex("\"[^\"\\n]*pg_advisory")

        /** The function anywhere on a line: a `.sq`/`.sql` file has no comments worth sparing. */
        val ADVISORY_LOCK = Regex("pg_advisory", RegexOption.IGNORE_CASE)

        val SQL_EXTENSIONS = setOf("sq", "sqm", "sql")

        /** SQL files the scan saw when this guard was written (191, rounded down); raise it freely. */
        const val MIN_SCANNED_SQL_FILES = 150

        /** `src/main/...` or `src/jvmMain/...`, `src/commonMain/...` and the other `*Main` sets. */
        val MAIN_SOURCE_SET = Regex("/src/(main|[A-Za-z0-9]+Main)/")

        /** The engine's own Postgres write lock is the one place the SQL lives. */
        val SKIPPED_DIRS = setOf("platform/db")

        val SKIPPED_NAMES = setOf("build", ".claude", ".git", ".gradle", "node_modules", ".kotlin")

        /** Main Kotlin files the scan saw when this guard was written (rounded down); raise it freely. */
        const val MIN_SCANNED_FILES = 3000
    }
}
