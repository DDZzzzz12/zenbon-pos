package org.example.project.db.adapters

import app.cash.sqldelight.ColumnAdapter
import kotlinx.datetime.TimeZone
import kotlinx.datetime.toLocalDateTime
import kotlin.time.Instant

/**
 * [Instant] as fixed-width UTC ISO-8601 text with six fraction digits (`2026-11-04T08:15:00.120000Z`),
 * so text order equals time order. Decoding also accepts Postgres `timestamptz` text such as
 * `2026-11-04 08:15:00.12+00`.
 */
object InstantTextAdapter : ColumnAdapter<Instant, String> {
    override fun decode(databaseValue: String): Instant = Instant.parse(normalise(databaseValue))

    override fun encode(value: Instant): String = LocalDateTimeTextAdapter.encode(value.toLocalDateTime(TimeZone.UTC)) + "Z"

    private fun normalise(text: String): String {
        val withT = text.replace(' ', 'T')
        // A bare "+HH" or "-HH" offset (Postgres) needs minutes for the ISO parser.
        val offset = Regex("[+-]\\d{2}$").find(withT)?.takeIf { withT.indexOf('T') in 0 until it.range.first }
        return if (offset != null) "$withT:00" else withT
    }
}
