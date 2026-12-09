package org.example.project.testutils

import org.example.project.core.domain.dto.tse.TseDto
import org.example.project.features.tse.data.provider.unavailable.UnavailableTseSignProvider
import org.example.project.features.tse.domain.provider.TseSignProvider
import java.util.concurrent.atomic.AtomicInteger

/**
 * A TSE signing connection for `POST /api/tse/restart`: [restartConnection] answers [restartAnswer] (or throws
 * [restartFailure]) and counts its calls, so the restart sequence never re-initializes a real device. Every other
 * call falls through to [UnavailableTseSignProvider].
 */
class FakeTseSignProvider(
    private val restartAnswer: TseDto.HealthCheckResultDto? = null,
    private val restartFailure: RuntimeException? = null,
) : TseSignProvider by UnavailableTseSignProvider() {
    val restarts = AtomicInteger()

    override suspend fun restartConnection(): TseDto.HealthCheckResultDto? {
        restarts.incrementAndGet()
        restartFailure?.let { throw it }
        return restartAnswer
    }
}
