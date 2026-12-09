package org.example.project.features.fiscalgolden

import kotlinx.datetime.LocalDateTime
import kotlinx.datetime.TimeZone
import org.example.project.utils.formatter.TimeProvider

/**
 * The shop clock of the fiscal golden scenario. It moves only when [at] is called, so how often the
 * code under test reads `currentTimeStamp()` cannot change any value it writes.
 */
class GoldenClock : TimeProvider {
    @Volatile var now: LocalDateTime = LocalDateTime.parse("2026-03-02T08:00")

    /** Sets the shop time to [text], an ISO local date-time such as `2026-03-02T09:00`. */
    fun at(text: String) {
        now = LocalDateTime.parse(text)
    }

    override fun now(): LocalDateTime = now

    override fun getTimeZone(): TimeZone = TimeZone.of("Europe/Berlin")
}
