package org.example.project.ecr.db

import app.cash.sqldelight.ColumnAdapter
import kotlinx.datetime.LocalTime

/**
 * [LocalTime] as fixed-width `HH:MM:SS.ffffff` text (`08:00:00.000000`): `LocalTime.toString()` drops a
 * zero second and fraction (`08:00`), which would make text comparison on SQLite disagree with time
 * order; a fixed width keeps them equal. Sub-microsecond digits are truncated, matching the
 * microsecond precision of a Postgres `time` column.
 *
 * Decoding accepts a fraction of any length or none at all, which is what a Postgres `time`
 * column returns through `getString` (`08:00:00`); longer fractions are truncated to microseconds.
 *
 * Lives in `:ecr-sqldelight` rather than `:platform-db` so it cannot collide with a parallel session's
 * adapter; move it there when a second area needs one.
 */
object LocalTimeTextAdapter : ColumnAdapter<LocalTime, String> {
    private const val NANOS_PER_MICRO = 1_000
    private const val MICRO_DIGITS = 6

    override fun decode(databaseValue: String): LocalTime {
        val text = databaseValue.trim()
        val dot = text.indexOf('.')
        if (dot < 0) return LocalTime.parse(text)
        val fraction = text.substring(dot + 1).padEnd(MICRO_DIGITS, '0').take(MICRO_DIGITS)
        return LocalTime.parse(text.substring(0, dot + 1) + fraction)
    }

    override fun encode(value: LocalTime): String =
        buildString {
            append(value.hour.pad2())
            append(':').append(value.minute.pad2())
            append(':').append(value.second.pad2())
            append('.').append((value.nanosecond / NANOS_PER_MICRO).toString().padStart(MICRO_DIGITS, '0'))
        }

    private fun Int.pad2(): String = toString().padStart(2, '0')
}
