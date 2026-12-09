package org.example.project.testutils

import kotlinx.datetime.LocalDateTime
import kotlinx.datetime.toJavaLocalDateTime
import kotlinx.datetime.toKotlinLocalDateTime
import java.time.temporal.ChronoUnit

/**
 * Drops the sub-microsecond digits `currentTimeStamp()` can carry, leaving the precision a
 * timestamp column actually stores.
 *
 * `Clock.System.now()` resolves to microseconds on macOS but to nanoseconds on Linux, while
 * PostgreSQL holds microseconds — so a test that writes a raw `currentTimeStamp()` and then
 * compares it against the value read back passes on a developer's Mac and fails on a CI runner,
 * on a digit no column can keep. Truncate the value on the way in and the comparison measures the
 * round-trip instead of the clock.
 */
fun LocalDateTime.atStoredPrecision(): LocalDateTime = toJavaLocalDateTime().truncatedTo(ChronoUnit.MICROS).toKotlinLocalDateTime()
