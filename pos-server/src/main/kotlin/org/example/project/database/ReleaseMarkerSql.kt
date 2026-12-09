package org.example.project.database

import org.example.project.db.EngineKind

/**
 * Adapts a release-marker migration script (`V{N}__release_x_y_z.sql`, an `INSERT INTO changelog_release`) to the
 * engine that runs it at boot.
 *
 * The markers are written for PostgreSQL, where the six note columns are `jsonb` and every literal carries a
 * `'::jsonb` cast. On SQLite those columns are plain text, so the cast is removed and the literal is stored as
 * written. Any other PostgreSQL-only token left in a marker (`::` casts, `jsonb`, `now()`, `RETURNING`) is refused
 * by name instead of being handed to SQLite, so a future marker that needs more than the cast fails a test rather
 * than silently losing its release notes on a demo install.
 *
 * `release_date` is a timestamp column; PostgreSQL widens the marker's bare `'YYYY-MM-DD'` literal itself, SQLite
 * stores it verbatim and the timestamp adapter then cannot read it back (a backup of the demo failed on it), so the
 * bare date literal is written as midnight.
 */
object ReleaseMarkerSql {
    private const val JSONB_CAST = "'::jsonb"
    private val BARE_DATE_LITERAL = Regex("'(\\d{4}-\\d{2}-\\d{2})'")
    private val POSTGRES_ONLY_TOKENS = listOf("::", "jsonb", "now()", "RETURNING")

    /** The script to execute on [kind]: PostgreSQL unchanged, SQLite without the `'::jsonb` casts. */
    fun forEngine(
        kind: EngineKind,
        sql: String,
        marker: String = "release marker",
    ): String {
        if (kind == EngineKind.POSTGRES) return sql
        val stripped = sql.replace(JSONB_CAST, "'").replace(BARE_DATE_LITERAL, "'$1T00:00:00.000000'")
        // Whole-line SQL comments are prose (V90's header mentions "::jsonb"); only executable text is checked.
        val executable = stripped.lines().filterNot { it.trimStart().startsWith("--") }.joinToString("\n")
        val leftover = POSTGRES_ONLY_TOKENS.firstOrNull { executable.contains(it) }
        check(leftover == null) { "$marker contains the PostgreSQL-only token '$leftover'; it cannot be seeded on ${kind.name}" }
        return stripped
    }
}
