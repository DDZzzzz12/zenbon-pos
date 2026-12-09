package org.example.project.db.adapters

import app.cash.sqldelight.ColumnAdapter
import kotlinx.datetime.LocalDate

/**
 * [LocalDate] as ISO-8601 calendar-date text (`2026-02-28`), fixed width, so text order is date order.
 * Postgres `date` columns return the same form, so one adapter serves both engines. Decoding accepts only
 * that form: unpadded text (`2026-2-28`) is rejected with [IllegalArgumentException].
 */
object LocalDateTextAdapter : ColumnAdapter<LocalDate, String> {
    override fun decode(databaseValue: String): LocalDate = LocalDate.parse(databaseValue)

    override fun encode(value: LocalDate): String = value.toString()
}
