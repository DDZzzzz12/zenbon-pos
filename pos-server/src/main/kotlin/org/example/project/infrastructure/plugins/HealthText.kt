package org.example.project.infrastructure.plugins

import org.example.project.db.EngineKind

/**
 * The plain-text body of `GET /health` when the database is initialised.
 *
 * PostgreSQL keeps the format it always had (`OK - Database connected. Pool stats: {...}` plus the optional drift
 * line), byte for byte. SQLite, which is test and demo only, says so on a second line and has no pool statistics and
 * no drift report.
 */
object HealthText {
    /** The SQLite-only second line. */
    const val SQLITE_ENGINE_LINE = "Database engine: SQLite (test/demo only)"

    /** Builds the body for [kind]; [poolStats] and [driftLine] are only read on PostgreSQL. */
    fun connected(
        kind: EngineKind,
        poolStats: () -> Map<String, Any>,
        driftLine: () -> String?,
    ): String =
        when (kind) {
            EngineKind.SQLITE -> "OK - Database connected (SQLite). Pool stats: n/a\n$SQLITE_ENGINE_LINE"
            else -> "OK - Database connected. Pool stats: ${poolStats()}" + (driftLine()?.let { "\n$it" } ?: "")
        }
}
