package org.example.project.db.adapters

import app.cash.sqldelight.ColumnAdapter
import kotlinx.datetime.LocalDateTime
import kotlinx.datetime.number

/**
 * [LocalDateTime] as fixed-width ISO-8601 text with exactly six fraction digits
 * (`2026-11-04T09:15:00.120000`). `LocalDateTime.toString()` drops trailing zero fractions, which
 * would make text comparison (`updated_at > ?`) disagree with time order; a fixed width keeps them
 * equal. Sub-microsecond digits are truncated, matching the server's timestamp precision — and
 * truncating a `since` bound keeps a strict greater-than correct.
 *
 * Decoding also accepts the text Postgres produces (`2026-11-04 09:15:00.12`): the separator is
 * normalised to `T` and the fraction to six digits.
 */
object LocalDateTimeTextAdapter : ColumnAdapter<LocalDateTime, String> {
    override fun decode(databaseValue: String): LocalDateTime = LocalDateTime.parse(normalise(databaseValue))

    override fun encode(value: LocalDateTime): String =
        buildString {
            append(value.year.toString().padStart(4, '0'))
            append('-').append(value.month.number.pad2())
            append('-').append(value.day.pad2())
            append('T').append(value.hour.pad2())
            append(':').append(value.minute.pad2())
            append(':').append(value.second.pad2())
            append('.').append((value.nanosecond / NANOS_PER_MICRO).toString().padStart(MICRO_DIGITS, '0'))
        }

    private const val NANOS_PER_MICRO = 1_000
    private const val MICRO_DIGITS = 6

    private fun Int.pad2(): String = toString().padStart(2, '0')

    private fun normalise(text: String): String {
        val withT = text.replace(' ', 'T')
        val dot = withT.indexOf('.')
        if (dot < 0) return withT
        val fraction = withT.substring(dot + 1)
        return withT.substring(0, dot + 1) + fraction.padEnd(MICRO_DIGITS, '0').take(MICRO_DIGITS)
    }
}
