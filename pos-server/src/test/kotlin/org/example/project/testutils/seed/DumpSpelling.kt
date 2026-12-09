package org.example.project.testutils.seed

import org.example.project.db.EngineKind

/**
 * How a stored value is spelled in a row dump, so one golden serves both engines. The goldens carry what PostgreSQL's
 * `ResultSet.getString` answers: `TRUE`/`FALSE` for a boolean, `2026-03-02 22:00:00` (fraction digits only when
 * non-zero, trailing zeros dropped) for a `timestamp`. SQLite stores `1`/`0` and the fixed-width `T` text of
 * `LocalDateTimeTextAdapter` (`2026-03-02T22:00:00.000000`), so for SQLITE [spell] converts by the column's Postgres type
 * ([PgColumnTypes]); every other value, and every value on POSTGRES, is returned as read. Test code only: the stored
 * values are never changed, only how a dump writes them.
 */
object DumpSpelling {
    fun spell(
        kind: EngineKind,
        table: String,
        column: String,
        raw: String?,
    ): String? {
        if (raw == null || kind != EngineKind.SQLITE) return raw
        return when (PgColumnTypes.of(table, column)) {
            "bool" -> bool(raw)
            "timestamp" -> timestamp(raw)
            "timestamptz" -> error("$table.$column is timestamptz: Postgres spells it with the session offset, no dump spelling is defined")
            else -> raw
        }
    }

    private fun bool(raw: String): String =
        when (raw) {
            "1" -> "TRUE"
            "0" -> "FALSE"
            else -> error("not a SQLite boolean: $raw")
        }

    private fun timestamp(raw: String): String {
        val spaced = raw.replace('T', ' ')
        val dot = spaced.indexOf('.')
        if (dot < 0) return spaced
        val fraction = spaced.substring(dot + 1).trimEnd('0')
        return if (fraction.isEmpty()) spaced.substring(0, dot) else spaced.substring(0, dot + 1) + fraction
    }
}
