package org.example.project.features.tse.domain.models

import kotlinx.datetime.LocalDateTime
import org.example.project.core.domain.enums.tse.TseEntityType
import org.example.project.core.domain.enums.tse.TseSigningStatus

/**
 * One row of `tse_signing_queue`: a Vorgang waiting for a (re)try against the TSE ("Nachsignieren").
 *
 * [openTseTransactionNumber] is vestigial (TSER-12): the signer resumes by (reference, entity type) and nothing reads
 * it. [priority] is still written but no longer read by the ready query, which drains oldest first (E2E R2-4).
 * [tseTransactionId] links the signed transaction once the entry is SIGNED.
 */
data class TseSigningQueueRecord(
    val id: Long,
    val referenceId: String,
    val openTseTransactionNumber: Long?,
    val entityType: TseEntityType,
    val processType: String,
    val processData: String,
    val clientId: String,
    val signingStatus: TseSigningStatus,
    val retryCount: Int,
    val maxRetries: Int,
    val lastError: String?,
    val lastErrorCode: String?,
    val createdAt: LocalDateTime,
    val lastAttemptAt: LocalDateTime?,
    val signedAt: LocalDateTime?,
    val nextRetryAt: LocalDateTime?,
    val priority: Int,
    val tseTransactionId: Long?,
) {
    /**
     * Checks if this queue entry can be retried.
     *
     * @return true if retry is allowed based on status and retry count
     */
    fun canRetry(): Boolean = signingStatus.canRetry() && retryCount < maxRetries

    /**
     * Checks if this entry has exceeded the maximum retry limit.
     *
     * @return true if max retries exceeded
     */
    fun isMaxRetriesExceeded(): Boolean = retryCount >= maxRetries

    /**
     * Calculates the next retry delay using exponential backoff.
     *
     * Backoff formula: min(baseDelay * 2^retryCount, maxDelay)
     * - Base delay: 60 seconds (1 minute)
     * - Max delay: 300 seconds (5 minutes)
     *
     * @return Delay in seconds until next retry
     */
    fun calculateNextRetryDelay(): Long {
        val baseDelaySeconds = 60L
        val maxDelaySeconds = 300L
        val exponentialDelay = baseDelaySeconds * (1L shl minOf(retryCount, 4))
        return minOf(exponentialDelay, maxDelaySeconds)
    }
}
