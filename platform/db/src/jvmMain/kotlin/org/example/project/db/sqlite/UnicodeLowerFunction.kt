package org.example.project.db.sqlite

import org.sqlite.Function
import org.sqlite.core.Codes
import java.sql.Connection

/**
 * SQLite's built-in `lower()` folds ASCII only ('Ä' stays), PostgreSQL's folds every letter. This replacement
 * lower-cases with [String.lowercase] (`Locale.ROOT`), the same rule the repositories use on the search pattern,
 * so `lower(col) LIKE :pattern` matches 'Überbacken' for "über" on both engines. NULL stays NULL.
 *
 * An application-defined function of the same name overrides the built-in for the connection it is created on,
 * so it has to be installed on every connection ([install], called by [UnicodeSqliteJdbcDriver]).
 */
internal class UnicodeLowerFunction : Function() {
    override fun xFunc() {
        if (value_type(0) == Codes.SQLITE_NULL) result() else result(value_text(0).lowercase())
    }

    companion object {
        fun install(connection: Connection) {
            create(connection, "lower", UnicodeLowerFunction(), 1, FLAG_DETERMINISTIC)
        }
    }
}
