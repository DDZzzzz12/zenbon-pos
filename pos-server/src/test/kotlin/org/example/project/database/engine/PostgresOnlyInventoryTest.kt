package org.example.project.database.engine

import org.example.project.testutils.SourceRoots
import org.junit.jupiter.api.Test
import java.io.File
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * Guard for the engine setting (step 4 T8): a Postgres-only SQL construct may live only in a file that is
 * listed here with a reason. The server boots on PostgreSQL or SQLite, so a construct such as `pg_advisory_lock`
 * or `string_agg` in engine-neutral code would pass every Postgres test and break on the SQLite engine. Adding
 * one elsewhere fails this test; either move it behind the `DatabaseEngine` seam or add an allow-list row with
 * a one-line reason (plan `docs/superpowers/plans/2026-11-23-database-engine-framework-step4-engine-setting.md`).
 *
 * The scan reads every module's `src/main` and `src/<set>Main` tree (`.kt` and `.sq`), with comments (`/* */`, `//`, SQL `--`) removed, so
 * KDoc that names a construct does not count.
 */
class PostgresOnlyInventoryTest {
    /** The Postgres-only tokens; matched against code with comments stripped. */
    private val tokens =
        listOf(
            "pg_advisory",
            "pg_class",
            "information_schema",
            "string_agg",
            "FOR UPDATE",
            "::jsonb",
            "to_regclass",
            "setval(",
        )

    /** Further Postgres-only functions/clauses; matched case-insensitively because SQL keywords are written either way. */
    private val caseInsensitiveTokens =
        listOf(
            "ILIKE",
            "SKIP LOCKED",
            "date_trunc",
            "unnest",
            "array_agg",
        )

    private val copyFormat = Regex("COPY [^\\n]*FORMAT")

    /** File name (unique per repo) to the reason it may hold a Postgres-only construct. */
    private val allowList: Map<String, String> =
        mapOf(
            "PostgresEngineSql.kt" to "the Postgres engine's own SQL dialect (sequence reset via setval)",
            "PostgresSessionLock.kt" to "Postgres session advisory lock; SQLite has its own single-writer lock",
            "PostgresWriteLock.kt" to "Postgres transaction advisory lock behind the WriteLock seam",
            "SchemaSnapshot.kt" to "test-support schema reader for the Postgres leg (information_schema, pg_class)",
            "SchemaFingerprint.kt" to "Postgres schema fingerprint for SchemaDriftCheck; not run on SQLite",
            "ArchiveTables.kt" to "Postgres backup engine: table list, COPY and sequence reset",
            "ForeignKeyIntegrityCheck.kt" to "Postgres backup engine: restore-time FK check over pg_class",
            "PostgresArchiveShape.kt" to "Postgres backup engine: archive shape from the catalogue",
            "PostgresCanonicalSelect.kt" to "Postgres backup engine: canonical SELECT/COPY per table",
            "RestoreRepairs.kt" to "Postgres backup engine: post-restore repairs (setval, to_regclass, string_agg)",
            "RestoreStaging.kt" to "Postgres backup engine: COPY ... FORMAT into the staging schema",
            "ReleaseMarkerSql.kt" to "holds the Postgres marker form on purpose; forEngine strips ::jsonb for SQLite",
        )

    @Test
    fun `no Postgres-only construct outside the allow-list`() {
        val files = scannedFiles()
        val kt = files.count { it.extension == "kt" }
        val sq = files.count { it.extension == "sq" }
        assertTrue(kt > 500, "scanned only $kt .kt files — the roots moved, the guard would pass vacuously")
        assertTrue(sq > 100, "scanned only $sq .sq files — the sqldelight/sql roots moved, the guard would pass vacuously")

        val offenders =
            files
                .filter { it.name !in allowList }
                .mapNotNull { file ->
                    val hits = hitsIn(strippedText(file))
                    if (hits.isEmpty()) null else "${SourceRoots.repoRoot.toPath().relativize(file.toPath())} -> $hits"
                }

        assertEquals(
            emptyList(),
            offenders,
            "Postgres-only construct outside the allow-list. Move it behind the DatabaseEngine seam or add an allow-list row " +
                "(plan 2026-11-23-database-engine-framework-step4-engine-setting.md, T8).",
        )
    }

    @Test
    fun `every allow-list row still names a file that holds a construct`() {
        val withHits =
            scannedFiles()
                .filter { hitsIn(strippedText(it)).isNotEmpty() }
                .map { it.name }
                .toSet()

        assertEquals(emptyList(), allowList.keys.filter { it !in withHits }, "stale allow-list row: the file no longer holds a Postgres-only construct")
    }

    private fun hitsIn(code: String): List<String> =
        tokens.filter { it in code } +
            caseInsensitiveTokens.filter { code.contains(it, ignoreCase = true) } +
            listOfNotNull("COPY FORMAT".takeIf { copyFormat.containsMatchIn(code) })

    private fun strippedText(file: File): String =
        file
            .readText()
            .replace(Regex("/\\*.*?\\*/", RegexOption.DOT_MATCHES_ALL), "")
            .lines()
            .joinToString("\n") { line ->
                // `.sq` files carry `--` SQL comments; `.kt` files `//` ones.
                if (file.extension == "sq") line.replace(Regex("--.*"), "") else line.replace(Regex("(?<!:)//.*"), "")
            }

    /**
     * Every `.kt`/`.sq` below a module's `src/main` or `src/<set>Main`, plus the server `.sq` files under
     * `<area>/sqldelight/sql` (queries and sqlite-schema). The `pgcheck` modules' `postgres-schema` is Postgres by design
     * and is skipped; the till client's sqldelight sits under `src/commonMain` and is already covered by the first root.
     */
    private fun scannedFiles(): List<File> {
        val root = SourceRoots.repoRoot
        val skip = setOf("build", ".git", ".gradle", ".claude", ".kotlin", "node_modules")
        return root
            .walkTopDown()
            .onEnter { it.name !in skip }
            .filter { it.isFile && it.extension in setOf("kt", "sq") }
            .filter { inScannedRoot(it.invariantSeparatorsPath) }
            .toList()
    }

    private fun inScannedRoot(path: String): Boolean {
        if ("/pgcheck/" in path || "/postgres-schema/" in path) return false
        return Regex("/src/(main|[a-zA-Z]+Main)/").containsMatchIn(path) || "/sqldelight/sql/" in path
    }
}
