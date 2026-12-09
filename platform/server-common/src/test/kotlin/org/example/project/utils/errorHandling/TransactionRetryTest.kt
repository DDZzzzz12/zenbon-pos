package org.example.project.utils.errorHandling

import io.ktor.http.HttpStatusCode
import kotlinx.coroutines.runBlocking
import org.example.project.core.error.PosErrorCode
import org.example.project.db.sqlite.SqliteErrors
import org.example.project.infrastructure.errors.PosException
import org.junit.jupiter.api.Test
import java.sql.SQLException
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

/**
 * [withRetryThrows] retries exactly what the engine's [org.example.project.db.DbErrors] classifies as a
 * serialization failure or deadlock, wherever it sits in the cause chain; everything else propagates on the
 * first attempt.
 */
class TransactionRetryTest {
    private val fast = RetryConfig(maxAttempts = 3, initialDelayMs = 1L, maxDelayMs = 2L)

    /** Fails with [failure] on the first [failures] attempts, then answers how many attempts it took. */
    private fun attemptsUntilSuccess(
        failure: () -> Exception,
        failures: Int = 1,
    ): Int {
        var attempts = 0
        return runBlocking {
            withRetryThrows("test", fast) {
                attempts++
                if (attempts <= failures) throw failure()
                attempts
            }
        }
    }

    /** The number of attempts made before [failure] escaped. */
    private fun attemptsUntilThrown(failure: () -> Exception): Pair<Int, Exception> {
        var attempts = 0
        val thrown =
            assertFailsWith<Exception> {
                runBlocking {
                    withRetryThrows("test", fast) {
                        attempts++
                        throw failure()
                    }
                }
            }
        return attempts to thrown
    }

    private fun wrapped(state: String) = RuntimeException("exposed wrapper", SQLException("inner", state))

    @Test
    fun `a serialization failure, a deadlock and H2's concurrent update are retried, also wrapped`() {
        for (state in listOf("40001", "40P01", "90131")) {
            assertEquals(2, attemptsUntilSuccess({ SQLException("conflict", state) }), state)
            assertEquals(2, attemptsUntilSuccess({ wrapped(state) }), "wrapped $state")
        }
    }

    @Test
    fun `a failure that keeps conflicting is rethrown after maxAttempts`() {
        val (attempts, thrown) = attemptsUntilThrown { SQLException("could not serialize access", "40001") }
        assertEquals(3, attempts)
        assertEquals("40001", (thrown as SQLException).sqlState)
    }

    @Test
    fun `constraint violations, a lock timeout and other exceptions are not retried`() {
        for (state in listOf("23505", "23503", "23514", "55P03", "42P01")) {
            assertEquals(1, attemptsUntilThrown { SQLException("x", state) }.first, state)
        }
        assertEquals(1, attemptsUntilThrown { IllegalStateException("not a database failure") }.first)
        // Matching by text is gone: only the engine's classification counts.
        assertEquals(1, attemptsUntilThrown { SQLException("could not serialize access, deadlock") }.first)
    }

    @Test
    fun `a PosException is not retried even when its cause is a serialization failure`() {
        val refusal = PosException(PosErrorCode.VALIDATION_FAILED, HttpStatusCode.BadRequest, "bad", cause = SQLException("x", "40001"))
        val (attempts, thrown) = attemptsUntilThrown { refusal }
        assertEquals(1, attempts)
        assertEquals(PosErrorCode.VALIDATION_FAILED, (thrown as PosException).code)
    }

    @Test
    fun `the errors passed in decide, so SQLite busy is not retried`() {
        var attempts = 0
        assertFailsWith<SQLException> {
            runBlocking {
                withRetryThrows("test", fast, errors = SqliteErrors()) {
                    attempts++
                    throw SQLException("[SQLITE_BUSY] The database file is locked (database is locked)")
                }
            }
        }
        assertEquals(1, attempts)
    }
}
