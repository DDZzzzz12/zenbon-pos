package org.example.project.features.zBon

import kotlinx.coroutines.runBlocking
import org.example.project.features.zBon.data.service.ClosingSuperseded
import org.example.project.utils.errorHandling.RetryConfig
import org.example.project.utils.errorHandling.withRetryThrows
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

/**
 * A superseded closing restarts from its pre-check (`PrerenderedClosing`), never inside the bind's database retry: the
 * retry would re-run the bind against the same stale rendering. [ClosingSuperseded] is not an `SQLException`, so
 * `withRetryThrows` passes it through on the first attempt.
 */
class ClosingSupersededRetryTest {
    @Test
    fun `ClosingSuperseded is not retried by withRetryThrows`() {
        var attempts = 0
        assertFailsWith<ClosingSuperseded> {
            runBlocking {
                withRetryThrows(operationName = "createReport", config = RetryConfig.CONSERVATIVE) {
                    attempts += 1
                    throw ClosingSuperseded()
                }
            }
        }
        assertEquals(1, attempts, "one attempt, no database retry")
    }
}
