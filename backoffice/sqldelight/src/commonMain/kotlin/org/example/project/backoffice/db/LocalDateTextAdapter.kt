package org.example.project.backoffice.db

import app.cash.sqldelight.ColumnAdapter
import kotlinx.datetime.LocalDate

/**
 * [LocalDate] as ISO-8601 `yyyy-MM-dd` text (`2026-11-05`) — fixed width for every four-digit year, so
 * text comparison on SQLite agrees with date order.
 *
 * Decoding accepts the same text a Postgres `date` column returns through `getString`
 * (`2026-11-05`), unchanged; surrounding whitespace is ignored.
 *
 * Lives in `:backoffice-sqldelight` rather than `:platform-db` so it cannot collide with a parallel
 * session's adapter; deduplicate when a second area needs one.
 */
object LocalDateTextAdapter : ColumnAdapter<LocalDate, String> {
    override fun decode(databaseValue: String): LocalDate = LocalDate.parse(databaseValue.trim())

    override fun encode(value: LocalDate): String = value.toString()
}
