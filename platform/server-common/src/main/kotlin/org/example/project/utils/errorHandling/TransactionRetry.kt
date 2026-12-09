/**
 * Transaction retry utilities for handling serialization failures and deadlocks.
 *
 * Provides automatic retry logic for database operations that fail due to
 * concurrent transaction conflicts (SERIALIZABLE isolation) or deadlocks.
 * Does NOT retry business logic errors or unique constraint violations.
 *
 * Throws-style only — the legacy Result-based `execute`/`withRetry` was
 * removed in Stage C cleanup; use [withRetryThrows] / [executeThrowing].
 *
 * @since 1.0.0
 * @author Generated with Claude Code
 */
package org.example.project.utils.errorHandling

import kotlinx.coroutines.delay
import org.example.project.db.DbErrorKind
import org.example.project.db.DbErrors
import org.example.project.db.postgres.PostgresErrors
import org.example.project.infrastructure.errors.PosException
import org.slf4j.LoggerFactory
import java.sql.SQLException
import kotlin.math.pow

/**
 * Configuration for transaction retry behavior.
 */
data class RetryConfig(
    val maxAttempts: Int = 3,
    val initialDelayMs: Long = 50L,
    val maxDelayMs: Long = 1000L,
    val backoffMultiplier: Double = 2.0,
) {
    companion object {
        val DEFAULT = RetryConfig()

        val AGGRESSIVE =
            RetryConfig(
                maxAttempts = 5,
                initialDelayMs = 25L,
                maxDelayMs = 500L,
            )

        val CONSERVATIVE =
            RetryConfig(
                maxAttempts = 2,
                initialDelayMs = 100L,
                maxDelayMs = 500L,
            )
    }
}

/**
 * Retry handler for database transactions.
 *
 * Automatically retries operations that fail due to serialization conflicts
 * or deadlocks, with exponential backoff. The engine's [DbErrors] decides: a failure is retried
 * exactly when it is [DbErrorKind.SERIALIZATION_FAILURE] (PostgreSQL SQLSTATE 40001, 40P01; H2's
 * 90131 too). Unique-constraint, foreign-key and check-constraint violations, a
 * lock timeout ([DbErrorKind.BUSY]) and every non-database exception propagate at once.
 */
object TransactionRetry {
    private val logger = LoggerFactory.getLogger(TransactionRetry::class.java)

    /**
     * Execute a database operation with automatic retry on retryable database
     * exceptions. Non-retryable exceptions (including [org.example.project.
     * infrastructure.errors.PosException]) propagate immediately.
     */
    suspend fun <T> executeThrowing(
        config: RetryConfig = RetryConfig.DEFAULT,
        operationName: String = "database operation",
        errors: DbErrors = PostgresErrors,
        block: suspend () -> T,
    ): T {
        var attempt = 0
        var lastException: Throwable? = null

        while (attempt < config.maxAttempts) {
            attempt++
            try {
                val value = block()
                if (attempt > 1) {
                    logger.info("$operationName succeeded on attempt $attempt")
                }
                return value
            } catch (e: Exception) {
                if (!isRetryable(e, errors)) {
                    throw e
                }
                // INFO, not WARN: a conflict that the next attempt resolves is ordinary contention
                // (real-TSE QA rt14). Exhausting the attempts is still logged at ERROR below.
                logger.info("$operationName hit a retryable conflict on attempt $attempt: ${e.message}")
                lastException = e
            }

            if (attempt >= config.maxAttempts) {
                logger.error("$operationName failed after $attempt attempts")
                break
            }

            val delay = calculateDelay(attempt, config)
            logger.debug("Retrying $operationName in ${delay}ms (attempt ${attempt + 1}/${config.maxAttempts})")
            delay(delay)
        }

        throw lastException ?: RuntimeException("$operationName failed after retries")
    }

    /** A serialization failure or deadlock along [exception]'s cause chain, as [errors] classifies it. */
    private fun isRetryable(
        exception: Throwable,
        errors: DbErrors,
    ): Boolean {
        // A PosException is a decision already made, even when it carries a database cause.
        if (exception is PosException) return false
        return when (errors.kindOf(exception)) {
            DbErrorKind.SERIALIZATION_FAILURE -> true
            DbErrorKind.UNIQUE_VIOLATION -> {
                // Only for a violation the block threw itself (raw or one wrapper deep, as before): a caller that
                // translates a deeper one (BillWriteConflict, ArNumberConflict) expects it.
                if (exception is SQLException || exception.cause is SQLException) {
                    logger.error("Unique constraint violation detected - THIS INDICATES A BUG: ${exception.message}")
                }
                false
            }
            else -> false
        }
    }

    /**
     * Exponential backoff with 10% jitter, capped at [RetryConfig.maxDelayMs].
     */
    private fun calculateDelay(
        attempt: Int,
        config: RetryConfig,
    ): Long {
        val exponentialDelay = config.initialDelayMs * config.backoffMultiplier.pow((attempt - 1).toDouble())
        val jitter = (Math.random() * config.initialDelayMs * 0.1).toLong()
        return minOf((exponentialDelay + jitter).toLong(), config.maxDelayMs)
    }
}

/**
 * Retries on retryable database exceptions (serialization failures and
 * deadlocks, as [errors] classifies them). Non-retryable exceptions (including
 * [org.example.project.infrastructure.errors.PosException]) propagate immediately.
 * [errors] defaults to [PostgresErrors], the server's engine; a caller that can run on SQLite passes its engine's errors.
 */
suspend fun <T> withRetryThrows(
    operationName: String,
    config: RetryConfig = RetryConfig.DEFAULT,
    errors: DbErrors = PostgresErrors,
    block: suspend () -> T,
): T = TransactionRetry.executeThrowing(config, operationName, errors, block)
