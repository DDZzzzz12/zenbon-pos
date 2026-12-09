/**
 * Implementation of TseSigningQueueService for queue-based TSE signing.
 *
 * Provides business logic for the "Nachsignieren" (late signing) system
 * enabling German KassenSichV compliance with business continuity during
 * TSE outages.
 *
 * All errors surface as [PosException] (B1 amendment); see the cross-walk
 * table in `docs/superpowers/plans/2026-05-04-poserror-tse-migration.md`.
 *
 * @since 1.0.0
 * @author Generated with Claude Code
 */
package org.example.project.features.tse.data.service

import io.ktor.http.HttpStatusCode
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import kotlinx.datetime.DateTimeUnit
import kotlinx.datetime.LocalDateTime
import kotlinx.datetime.minus
import kotlinx.datetime.plus
import kotlinx.datetime.toInstant
import kotlinx.datetime.toLocalDateTime
import org.example.project.core.domain.dto.tse.TseSigningQueueDto
import org.example.project.core.domain.enums.tse.TseEntityType
import org.example.project.core.domain.enums.tse.TseLateSigningReason
import org.example.project.core.domain.enums.tse.TseSigningStatus
import org.example.project.core.error.PosErrorCode
import org.example.project.db.Transactor
import org.example.project.features.audit.data.service.TransactionAuditEntry
import org.example.project.features.audit.data.service.TransactionAuditRows
import org.example.project.features.audit.domain.repository.AuditWriteRepository
import org.example.project.features.audit.domain.service.TransactionAuditService
import org.example.project.features.kassenbuch.domain.repository.KassenbuchRecordRepository
import org.example.project.features.tse.domain.dto.toQueueEntryResponseDto
import org.example.project.features.tse.domain.models.NewTseSigningQueueEntry
import org.example.project.features.tse.domain.models.TseEnqueueRequest
import org.example.project.features.tse.domain.models.TseSigningQueueRecord
import org.example.project.features.tse.domain.models.TseTransactionRecord
import org.example.project.features.tse.domain.provider.TseSignProvider
import org.example.project.features.tse.domain.repository.TseLateSigningRepository
import org.example.project.features.tse.domain.repository.TseSigningQueueRepository
import org.example.project.features.tse.domain.repository.TseTransactionRepository
import org.example.project.features.tse.domain.service.TseSigningQueueService
import org.example.project.infrastructure.errors.PosException
import org.example.project.infrastructure.plugins.TRACE_ID_MDC_KEY
import org.example.project.utils.formatter.currentTimeStamp
import org.example.project.utils.formatter.getTimeZone
import org.slf4j.LoggerFactory
import org.slf4j.MDC
import kotlin.time.ExperimentalTime
import org.example.project.features.tse.domain.dto.TseSigningQueueDto as ServerQueueDto

/**
 * Every database step runs in its own `tx.run` and no device call, health check or [TransactionAuditService] call runs
 * inside one. The bookkeeping that follows a device answer (the signature, or the failure) runs under
 * [NonCancellable], so a cancelled worker cannot lose it. The `TSE_QUEUE_SIGNED` and `TSE_POSSIBLE_DOUBLE_SIGN` audit
 * rows are written after their bookkeeping commits, best effort; the `TSE_QUEUE_CANCELLED` row is written inside the
 * cancel's own transaction through [auditRows], because the abandonment and its record are one act.
 */
@Suppress("LongParameterList") // collaborators, each needed
@OptIn(ExperimentalTime::class)
class TseSigningQueueServiceImpl(
    private val queueRepository: TseSigningQueueRepository,
    private val tseTransactionRepository: TseTransactionRepository,
    private val tseSignClient: TseSignProvider,
    private val transactionAuditService: TransactionAuditService,
    private val statusWriter: TseVorgangStatusWriter,
    private val tx: Transactor,
    private val kassenbuch: KassenbuchRecordRepository,
    private val lateSigningRepository: TseLateSigningRepository,
    private val signer: TseVorgangSigner,
    private val auditRows: AuditWriteRepository,
    private val openTanrExplainer: TseOpenTanrExplainer,
) : TseSigningQueueService {
    private val logger = LoggerFactory.getLogger(TseSigningQueueServiceImpl::class.java)

    companion object {
        /**
         * M7: audit operation recorded when a TSE response was LOST after the request was sent.
         *
         * The device may already hold a signature for the payload, and nothing was persisted
         * locally, so the outcome is unknowable from here. We still retry — a Vorgang must not stay
         * unsigned — but the possible duplicate must be EXPLAINABLE to an auditor comparing the TSE
         * TAR export against the DSFinV-K data, rather than sitting unexplained in the WORM.
         */
        const val TSE_POSSIBLE_DOUBLE_SIGN = "TSE_POSSIBLE_DOUBLE_SIGN"

        /** M8: audit operation recorded when an operator abandons a Vorgang's Nachsignierung. */
        const val TSE_QUEUE_CANCELLED = "TSE_QUEUE_CANCELLED"

        /** A Nachsignierung that ended FAILED after its last retry (follow-up 6(b)). */
        const val TSE_QUEUE_FAILED = "TSE_QUEUE_FAILED"

        /**
         * An error meaning the device was never reached: the attempt does not count against the entry's retries
         * (B6(a)). The entry stays QUEUED, its retry count unchanged, and is tried again in
         * [UNREACHED_RETRY_DELAY_SECONDS], so an outage of any length never turns an entry FAILED.
         * `TSE_COMMUNICATION_TIMEOUT` is not one of them: the request reached the device and may have been signed.
         */
        private val DEVICE_NOT_REACHED_CODES =
            setOf(
                PosErrorCode.TSE_CONNECTION_FAILED.name,
                PosErrorCode.TSE_UNREACHABLE.name,
                PosErrorCode.TSE_HARDWARE_NOT_FOUND.name,
                PosErrorCode.TSE_INVALID_MOUNT_POINT.name,
                PosErrorCode.TSE_NOT_OPERATIONAL.name,
            )

        /** The wait after an attempt that never reached the device: the longest back-off step of a counted one. */
        private const val UNREACHED_RETRY_DELAY_SECONDS = 300L

        private const val SECONDS_PER_MINUTE = 60L

        /** An error meaning the device itself is unavailable: signing the rest of the batch would fail too, and overtake. */
        private val BATCH_STOP_CODES = DEVICE_NOT_REACHED_CODES + PosErrorCode.TSE_COMMUNICATION_TIMEOUT.name
    }

    /*
     * Trace ids on this service's audit rows, by entry point:
     *
     *  - [retryEntry] and [cancelEntry] are REQUEST-BACKED — their only callers are
     *    `TseSigningQueueRoutes`, driven by the operator's queue screen — so each captures
     *    `MDC.get(TRACE_ID_MDC_KEY)` at its own top, before any transaction, and threads it down.
     *    That is the ONLY place MDC is read in this file.
     *  - [processBatch], the sweeper, passes an explicit null.
     *  - [processEntry]'s public one-arg form also passes an explicit null. It has no caller in
     *    pos-server today; both production paths use the private overload. Reading MDC there would
     *    hand a future background caller whatever the pooled thread happened to hold, which is the
     *    hazard [processBatch]'s own comment calls worse than none — so the capture stays in the two
     *    methods that can justify it, and this form is honest about having no request behind it.
     */

    override suspend fun enqueue(
        referenceId: String,
        entityType: TseEntityType,
        processType: String,
        processData: String,
        clientId: String,
        reason: TseLateSigningReason,
        reasonText: String,
        openTseTransactionNumber: Long?,
    ): TseSigningQueueDto.QueueEntryResponseDto {
        val request = TseEnqueueRequest(referenceId, entityType, processType, processData, clientId, reason, reasonText, openTseTransactionNumber)
        return tx.run(write = true) { enqueueInTransaction(request) }
    }

    override fun enqueueInTransaction(request: TseEnqueueRequest): TseSigningQueueDto.QueueEntryResponseDto {
        logger.info("Enqueueing ${request.entityType} ${request.referenceId} for TSE signing")
        requireFiscalKassenbuch(request)

        // The Vorgang's permanent Nachsignierung record: why and since when. First queueing wins,
        // so a retry or the pending sweeper never overwrites the original cause.
        lateSigningRepository.recordQueued(request.entityType, request.referenceId, currentTimeStamp(), request.reason, request.reasonText)

        // The entry still being worked on, not the newest open one: a newer FAILED entry must not hide an older
        // QUEUED one and open a second entry for the same Vorgang.
        val existing = queueRepository.findActiveByReference(request.referenceId, request.entityType)
        if (existing != null) {
            logger.warn("${request.entityType} ${request.referenceId} already queued (ID=${existing.id})")
            return existing.toQueueEntryResponseDto()
        }

        val entry =
            queueRepository.create(
                NewTseSigningQueueEntry(
                    referenceId = request.referenceId,
                    entityType = request.entityType,
                    processType = request.processType,
                    processData = request.processData,
                    clientId = request.clientId,
                    priority = request.entityType.getSigningPriority(),
                    openTseTransactionNumber = request.openTseTransactionNumber,
                ),
            )
        logger.info("Queue entry created: ID=${entry.id}, ${request.entityType} ${request.referenceId}")

        statusWriter.write(request.referenceId, request.entityType, TseSigningStatus.PENDING)
        return entry.toQueueEntryResponseDto()
    }

    /**
     * Single unbypassable point: no future caller can queue safe cash for signing by writing its own query. Reads
     * is_fiscal directly from the cash book — the source of truth — not the stored NOT_APPLICABLE status, which is a
     * consequence of it.
     */
    private fun requireFiscalKassenbuch(request: TseEnqueueRequest) {
        if (request.entityType != TseEntityType.KASSENBUCH) return
        val book = request.referenceId.toLongOrNull()?.let { kassenbuch.bookOf(it) }
        require(book == null || book.isFiscal) {
            "Refusing to enqueue kassenbuch entry ${request.referenceId}: cash book " +
                "'${book?.name}' is non-fiscal"
        }
    }

    /** No request is assumed behind this form; see the entry-point note above. */
    override suspend fun processEntry(queueEntryId: Long): TseSigningQueueDto.QueueEntryResponseDto = processEntry(queueEntryId, traceId = null)

    private suspend fun processEntry(
        queueEntryId: Long,
        traceId: String?,
    ): TseSigningQueueDto.QueueEntryResponseDto {
        logger.debug("Processing queue entry: $queueEntryId")
        val entry = tx.run { queueRepository.findById(queueEntryId) } ?: throw queueEntryNotFound(queueEntryId)
        if (!canAttempt(entry)) {
            logger.warn(
                "Queue entry $queueEntryId cannot be retried " +
                    "(status=${entry.signingStatus}, retries=${entry.retryCount}/${entry.maxRetries})",
            )
            return tx.run { (queueRepository.findById(queueEntryId) ?: throw queueEntryNotFound(queueEntryId)).toQueueEntryResponseDto() }
        }
        tx.run(write = true) {
            queueRepository.markAsProcessing(queueEntryId) ?: throw queueEntryNotFound(queueEntryId)
            statusWriter.write(entry.referenceId, entry.entityType, TseSigningStatus.PROCESSING)
        }

        // E2E R2-7: the device is called with NO database transaction open. The signer commits the
        // TANR before the device signs, and the signature right after, in their own transactions.
        val tseTransaction =
            try {
                signer.sign(TseSignRequest(entry.referenceId, entry.entityType, entry.processType, entry.processData, entry.clientId))
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                return recordFailure(entry, e, traceId)
            }

        return try {
            recordSuccess(entry, tseTransaction, traceId)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            // The signature is committed; the next attempt adopts it without calling the device.
            recordFailure(entry, e, traceId)
        }
    }

    /**
     * Whether this attempt may proceed. `canRetry()` answers for the ordinary states; PROCESSING is
     * additionally claimable once its LEASE has expired.
     *
     * PROCESSING is committed BEFORE the device call, so a kill during signing leaves the entry in
     * a status that `TseSigningStatus.canRetry()` refuses forever — a fiscal Vorgang unsigned,
     * never retried, never FAILED, with no alarm. The lease is applied here rather than by widening
     * the shared enum, because PROCESSING genuinely is not retryable while a worker holds it; only
     * an EXPIRED claim is. Resuming is safe: the signer adopts the STARTED row and finishes the
     * same transaction number instead of signing the payload again.
     *
     * The expiry is read from the shop clock ([currentTimeStamp], in the shop's zone), the clock that stamps
     * `last_attempt_at` and that the ready query's lease filter reads, so the two can never disagree (follow-up 5).
     */
    private fun canAttempt(entry: TseSigningQueueRecord): Boolean {
        if (entry.canRetry()) return true
        if (entry.signingStatus != TseSigningStatus.PROCESSING) return false
        if (entry.isMaxRetriesExceeded()) return false
        return processingLeaseExpired(entry)
    }

    /** Whether a PROCESSING [entry]'s claim is older than the lease, by the shop clock. */
    private fun processingLeaseExpired(entry: TseSigningQueueRecord): Boolean {
        val lastAttempt = entry.lastAttemptAt ?: return true
        return lastAttempt < shopNowPlusSeconds(-TseSigningQueueRepository.PROCESSING_LEASE_MINUTES * SECONDS_PER_MINUTE)
    }

    /** The shop clock ([currentTimeStamp]) moved by [seconds], counted in the shop's time zone. */
    private fun shopNowPlusSeconds(seconds: Long): LocalDateTime {
        val zone = getTimeZone()
        return currentTimeStamp()
            .toInstant(zone)
            .plus(seconds, DateTimeUnit.SECOND)
            .toLocalDateTime(zone)
    }

    /**
     * markAsSigned, the Vorgang's SIGNED status and link, the late-signing stamp: one transaction under
     * [NonCancellable], because the signature is already on the device. Then the `TSE_QUEUE_SIGNED` audit row, after
     * the commit and best effort: a failed audit insert must not roll the signed bookkeeping back.
     */
    private suspend fun recordSuccess(
        entry: TseSigningQueueRecord,
        tseTransaction: TseTransactionRecord,
        traceId: String?,
    ): TseSigningQueueDto.QueueEntryResponseDto =
        withContext(NonCancellable) {
            val signed =
                tx.run(write = true) {
                    val signed = queueRepository.markAsSigned(entry.id, tseTransaction.id) ?: throw queueEntryNotFound(entry.id)
                    statusWriter.write(entry.referenceId, entry.entityType, TseSigningStatus.SIGNED, tseTransaction.id)
                    // Keeps the Vorgang distinguishable from one signed on time once its status is SIGNED.
                    lateSigningRepository.markSigned(entry.entityType, entry.referenceId, currentTimeStamp(), tseTransaction.id)
                    signed
                }
            logger.info("Queue entry ${entry.id} signed successfully, tseTransactionId=${tseTransaction.id}")
            auditSigned(entry, tseTransaction, traceId)
            signed.toQueueEntryResponseDto()
        }

    /** Audit log for successful queued TSE signing (Nachsignieren). Best effort: a failure is logged, never thrown. */
    private suspend fun auditSigned(
        entry: TseSigningQueueRecord,
        tseTransaction: TseTransactionRecord,
        traceId: String?,
    ) {
        try {
            transactionAuditService.logTransaction(
                employeeId = "SYSTEM",
                employeeNumber = "SYSTEM",
                authorizationType = "AUTOMATIC",
                authorizingManagerId = "SYSTEM",
                operation = "TSE_QUEUE_SIGNED",
                entityType = entry.entityType.name,
                entityId = entry.referenceId,
                entityName = "Nachsignieren ${entry.entityType} ${entry.referenceId}",
                deviceId = entry.clientId,
                fiscalRecordId = tseTransaction.id.toString(),
                metadata =
                    mapOf(
                        "queueEntryId" to entry.id.toString(),
                        "retryCount" to entry.retryCount.toString(),
                        "processType" to entry.processType,
                    ),
                traceId = traceId,
            )
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            logger.error(
                "Audit log FAILED for TSE_QUEUE_SIGNED ${entry.entityType} ${entry.referenceId} — Nachsignieren not recorded",
                e,
            )
        }
    }

    /**
     * Retry or FAILED bookkeeping in one transaction under [NonCancellable], then the M7 timeout audit after the
     * commit, best effort.
     */
    private suspend fun recordFailure(
        entry: TseSigningQueueRecord,
        e: Exception,
        traceId: String?,
    ): TseSigningQueueDto.QueueEntryResponseDto =
        withContext(NonCancellable) {
            // B1: every failure must be counted, whatever its type. Counting only PosException let a
            // NON-PosException raised while PERSISTING the signature roll back markAsProcessing AND the
            // retry bookkeeping, so the worker re-signed the SAME payload on the TSE every
            // RETRY_INTERVAL_SECONDS forever — burning the device's finite signature budget with no alarm.
            val errorMessage = e.message ?: (e as? PosException)?.code?.name ?: e::class.simpleName ?: "unknown error"
            val errorCode = (e as? PosException)?.code?.name ?: e::class.simpleName ?: "UNKNOWN_ERROR"
            val result = tx.run(write = true) { recordAttemptFailed(entry, errorMessage, errorCode) }
            // M7: TSE_COMMUNICATION_TIMEOUT means the request REACHED the device and no response came back — the
            // TSE may already hold a signature for this payload, and nothing was persisted locally. We still retry (a
            // Vorgang must not stay unsigned), but the resulting duplicate has to be EXPLAINABLE to an auditor rather
            // than silently present in the WORM. TSE_CONNECTION_FAILED is different: the device never processed it,
            // so a retry carries no duplicate risk.
            if ((e as? PosException)?.code == PosErrorCode.TSE_COMMUNICATION_TIMEOUT) auditPossibleDoubleSign(entry, traceId)
            if (result.signingStatus == TseSigningStatus.FAILED) auditFailed(entry, errorMessage, errorCode, traceId)
            result.toQueueEntryResponseDto()
        }

    /**
     * The queue entry and its Vorgang after a failed attempt: QUEUED and not counted when the device was never reached,
     * FAILED at the last counted retry (that attempt counted too), else QUEUED with a back-off and one more retry.
     */
    private fun recordAttemptFailed(
        entry: TseSigningQueueRecord,
        errorMessage: String,
        errorCode: String,
    ): TseSigningQueueRecord {
        if (errorCode in DEVICE_NOT_REACHED_CODES) {
            logger.warn("Queue entry ${entry.id}: TSE not reached ($errorCode), retry in ${UNREACHED_RETRY_DELAY_SECONDS}s, not counted: $errorMessage")
            val nextRetryAt = shopNowPlusSeconds(UNREACHED_RETRY_DELAY_SECONDS)
            val deferred =
                queueRepository.markForRetryUncounted(entry.id, errorMessage, errorCode, nextRetryAt) ?: throw queueEntryNotFound(entry.id)
            statusWriter.write(entry.referenceId, entry.entityType, TseSigningStatus.QUEUED)
            return deferred
        }
        if (entry.retryCount + 1 >= entry.maxRetries) {
            logger.error("Queue entry ${entry.id} failed after max retries: $errorMessage")
            val failed = queueRepository.markAsFailed(entry.id, errorMessage, errorCode) ?: throw queueEntryNotFound(entry.id)
            statusWriter.write(entry.referenceId, entry.entityType, TseSigningStatus.FAILED)
            // The record no longer reads as pending, and the TANR left open gets its explanation (follow-up 6(b)).
            val now = currentTimeStamp()
            lateSigningRepository.markFailed(entry.entityType, entry.referenceId, now)
            openTanrExplainer.explainFailed(entry.entityType, entry.referenceId, now, entry.retryCount + 1, errorCode)
            return failed
        }
        val nextRetryDelay = entry.calculateNextRetryDelay()
        val nextRetryAt = shopNowPlusSeconds(nextRetryDelay)
        logger.warn("Queue entry ${entry.id} signing failed, queued for retry in ${nextRetryDelay}s: $errorMessage")
        val retried = queueRepository.markForRetry(entry.id, errorMessage, errorCode, nextRetryAt) ?: throw queueEntryNotFound(entry.id)
        statusWriter.write(entry.referenceId, entry.entityType, TseSigningStatus.QUEUED)
        return retried
    }

    /**
     * The `TSE_QUEUE_FAILED` row: a Vorgang's Nachsignierung ended FAILED after its last retry. Best effort, after the
     * FAILED bookkeeping committed, like the M7 row: a failure is logged, never thrown, so the failure is still counted.
     */
    private suspend fun auditFailed(
        entry: TseSigningQueueRecord,
        errorMessage: String,
        errorCode: String,
        traceId: String?,
    ) {
        try {
            transactionAuditService.logTransaction(
                employeeId = "SYSTEM",
                employeeNumber = "SYSTEM",
                authorizationType = "AUTOMATIC",
                authorizingManagerId = "SYSTEM",
                operation = TSE_QUEUE_FAILED,
                entityType = entry.entityType.name,
                entityId = entry.referenceId,
                entityName = "Nachsignieren fehlgeschlagen ${entry.entityType} ${entry.referenceId}",
                deviceId = entry.clientId,
                reason = errorMessage,
                metadata =
                    mapOf(
                        "queueEntryId" to entry.id.toString(),
                        "processType" to entry.processType,
                        "attempts" to (entry.retryCount + 1).toString(),
                        "errorCode" to errorCode,
                    ),
                traceId = traceId,
            )
        } catch (audit: CancellationException) {
            throw audit
        } catch (audit: Exception) {
            logger.error("Audit log FAILED for $TSE_QUEUE_FAILED ${entry.entityType} ${entry.referenceId}", audit)
        }
    }

    /** M7 audit row. Best effort: a failure is logged, never thrown. */
    private suspend fun auditPossibleDoubleSign(
        entry: TseSigningQueueRecord,
        traceId: String?,
    ) {
        try {
            transactionAuditService.logTransaction(
                employeeId = "SYSTEM",
                employeeNumber = "SYSTEM",
                authorizationType = "AUTOMATIC",
                authorizingManagerId = "SYSTEM",
                operation = TSE_POSSIBLE_DOUBLE_SIGN,
                entityType = entry.entityType.name,
                entityId = entry.referenceId,
                entityName = "Nachsignieren ${entry.entityType} ${entry.referenceId}",
                deviceId = entry.clientId,
                reason =
                    "TSE response lost after the request was sent; a retry may produce " +
                        "a second signature for the same Vorgang",
                metadata =
                    mapOf(
                        "queueEntryId" to entry.id.toString(),
                        "processType" to entry.processType,
                        "retryCount" to entry.retryCount.toString(),
                    ),
                traceId = traceId,
            )
        } catch (audit: CancellationException) {
            throw audit
        } catch (audit: Exception) {
            logger.error(
                "Audit log FAILED for $TSE_POSSIBLE_DOUBLE_SIGN ${entry.entityType} " +
                    "${entry.referenceId} — the duplicate risk is now UNRECORDED",
                audit,
            )
        }
    }

    override suspend fun processBatch(
        batchSize: Int,
        ignoreBackoff: Boolean,
    ): ServerQueueDto.BatchProcessingResultDto {
        logger.info("Processing batch of up to $batchSize queue entries")

        val startTime = System.currentTimeMillis()
        var processedCount = 0
        var successCount = 0
        var failureCount = 0
        var queuedForRetryCount = 0
        var skippedCount = 0
        val errors = mutableListOf<ServerQueueDto.ProcessingErrorDto>()

        val tseAvailable = isTseAvailable()
        if (!tseAvailable) {
            logger.warn("TSE not available, skipping batch processing")
            return ServerQueueDto.BatchProcessingResultDto(
                processedCount = 0,
                successCount = 0,
                failureCount = 0,
                queuedForRetryCount = 0,
                skippedCount = 0,
                processingTimeMs = System.currentTimeMillis() - startTime,
                errors = emptyList(),
            )
        }

        // The catch is outside the transaction: a failed read rolls back (it wrote nothing) and the batch is empty.
        val entries =
            try {
                tx.run { queueRepository.findReadyForProcessing(batchSize, ignoreBackoff) }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                logger.error("Failed to get queue entries: ${e.message}", e)
                emptyList()
            }

        logger.info("Found ${entries.size} entries ready for processing")

        for (entry in entries) {
            processedCount++
            try {
                // Explicit null. The sweeper is genuinely background work, and MDC is thread-local
                // on a pooled dispatcher — reading it here could pick up a trace id left behind by
                // whichever request last used this thread, and a WRONG trace id on a fiscal row is
                // worse than none.
                val updatedEntry = processEntry(entry.id, traceId = null)
                when (updatedEntry.signingStatus) {
                    TseSigningStatus.SIGNED -> successCount++
                    TseSigningStatus.QUEUED -> queuedForRetryCount++
                    TseSigningStatus.FAILED -> {
                        failureCount++
                        errors.add(
                            ServerQueueDto.ProcessingErrorDto(
                                queueEntryId = updatedEntry.id,
                                referenceId = updatedEntry.referenceId,
                                entityType = updatedEntry.entityType,
                                errorCode = updatedEntry.lastErrorCode,
                                errorMessage = updatedEntry.lastError ?: "Unknown error",
                            ),
                        )
                    }
                    else -> skippedCount++
                }
                if (updatedEntry.signingStatus != TseSigningStatus.SIGNED && updatedEntry.lastErrorCode in BATCH_STOP_CODES) {
                    val remaining = entries.size - processedCount
                    skippedCount += remaining
                    logger.warn("TSE unavailable mid-batch (${updatedEntry.lastErrorCode}); $remaining entries keep their turn")
                    break
                }
            } catch (e: Exception) {
                failureCount++
                errors.add(
                    ServerQueueDto.ProcessingErrorDto(
                        queueEntryId = entry.id,
                        referenceId = entry.referenceId,
                        entityType = entry.entityType,
                        errorCode = "PROCESSING_ERROR",
                        errorMessage = e.message ?: e::class.simpleName.orEmpty(),
                    ),
                )
            }
        }

        val processingTimeMs = System.currentTimeMillis() - startTime
        logger.info(
            "Batch processing complete: processed=$processedCount, success=$successCount, " +
                "failed=$failureCount, queued=$queuedForRetryCount, skipped=$skippedCount, time=${processingTimeMs}ms",
        )

        return ServerQueueDto.BatchProcessingResultDto(
            processedCount = processedCount,
            successCount = successCount,
            failureCount = failureCount,
            queuedForRetryCount = queuedForRetryCount,
            skippedCount = skippedCount,
            processingTimeMs = processingTimeMs,
            errors = errors,
        )
    }

    override suspend fun getQueueStatus(): TseSigningQueueDto.QueueStatusDto {
        logger.debug("Getting queue status")
        // The device is asked before, never inside, the read transaction.
        val tseAvailable = tseSignClient.checkHealth()?.healthy == true
        return tx.run {
            val statusCounts = queueRepository.getStatusCounts()
            val totalEntries = statusCounts.values.sum()

            // The OLDEST waiting entry, PENDING or QUEUED. This read PENDING only, newest first, so it
            // named the most recent entry and nothing once every entry had been tried (E2E round 4,
            // R4-8). The value is the entry's creation time; the client derives the age from it.
            val oldestPendingAge =
                queueRepository
                    .findOldestAwaitingSigning()
                    ?.createdAt
                    ?.toString()

            val averageRetryCount =
                if (totalEntries > 0) {
                    val failedEntries = queueRepository.findByStatus(TseSigningStatus.FAILED, limit = 100)
                    if (failedEntries.isNotEmpty()) failedEntries.map { it.retryCount }.average() else 0.0
                } else {
                    0.0
                }

            TseSigningQueueDto.QueueStatusDto(
                totalEntries = totalEntries,
                pendingCount = statusCounts[TseSigningStatus.PENDING] ?: 0,
                processingCount = statusCounts[TseSigningStatus.PROCESSING] ?: 0,
                queuedCount = statusCounts[TseSigningStatus.QUEUED] ?: 0,
                signedCount = statusCounts[TseSigningStatus.SIGNED] ?: 0,
                failedCount = statusCounts[TseSigningStatus.FAILED] ?: 0,
                cancelledCount = statusCounts[TseSigningStatus.CANCELLED] ?: 0,
                tseAvailable = tseAvailable,
                retryServiceRunning = TseSigningRetryService.isRunning(),
                oldestPendingAge = oldestPendingAge,
                averageRetryCount = averageRetryCount,
            )
        }
    }

    override suspend fun getEntry(queueEntryId: Long): TseSigningQueueDto.QueueEntryResponseDto =
        tx.run {
            val entry =
                queueRepository.findById(queueEntryId)
                    ?: throw queueEntryNotFound(queueEntryId)
            entry.toQueueEntryResponseDto()
        }

    override suspend fun listEntries(
        status: TseSigningStatus?,
        entityType: TseEntityType?,
        limit: Int,
        offset: Int,
    ): List<TseSigningQueueDto.QueueEntryResponseDto> =
        tx.run {
            val entries =
                when {
                    status != null -> queueRepository.findByStatus(status, limit, offset)
                    entityType != null -> queueRepository.findByEntityType(entityType, limit, offset)
                    else -> queueRepository.findByStatus(TseSigningStatus.PENDING, limit, offset)
                }
            entries.map { it.toQueueEntryResponseDto() }
        }

    override suspend fun retryEntry(queueEntryId: Long): TseSigningQueueDto.QueueEntryResponseDto {
        // A manual retry is request-backed: its only caller is TseSigningQueueRoutes, driven by an
        // operator. Captured HERE, before the transaction below, because MDC is thread-local and the
        // audit write happens inside processEntry — past two suspension points from this line.
        val traceId = MDC.get(TRACE_ID_MDC_KEY)
        logger.info("Manual retry requested for queue entry: $queueEntryId")

        tx.run {
            val entry = queueRepository.findById(queueEntryId) ?: throw queueEntryNotFound(queueEntryId)
            requireManuallyRetryable(entry)
        }
        requireTseReachable(queueEntryId)

        tx.run(write = true) {
            val entry =
                queueRepository.findById(queueEntryId)
                    ?: throw queueEntryNotFound(queueEntryId)
            requireManuallyRetryable(entry)
            queueRepository.updateStatus(queueEntryId, TseSigningStatus.PENDING)
                ?: throw queueEntryNotFound(queueEntryId)
            // A FAILED entry counted its last attempt (B6 6(d)), so its count is at the maximum: the operator's retry
            // allows one more counted attempt. Before, the uncounted last attempt left exactly that one free.
            if (queueRepository.allowOneMoreAttempt(queueEntryId)) {
                logger.info("Queue entry $queueEntryId: attempts used up, the manual retry allows one more")
            }
            // A FAILED Nachsignierung is open again (follow-up 6(b)).
            lateSigningRepository.clearFailed(entry.entityType, entry.referenceId)
        }

        // Trigger immediate processing (own transactions).
        return processEntry(queueEntryId, traceId)
    }

    /**
     * rt77: with no TSE answering, a manual retry used to answer 200 and quietly re-queue the entry, so the operator
     * who pressed "retry" saw a success. It now refuses before anything is written; the entry stays as it was and the
     * automatic retry picks it up once the TSE is back.
     */
    private suspend fun requireTseReachable(queueEntryId: Long) {
        if (isTseAvailable()) return
        throw PosException(
            code = PosErrorCode.TSE_UNREACHABLE,
            httpStatus = HttpStatusCode.ServiceUnavailable,
            message = "No TSE is reachable, so queue entry $queueEntryId cannot be signed now; it stays queued",
        )
    }

    /**
     * The server half of the queue screen's rule, which offers the retry only where `canRetry()` holds. A SIGNED entry
     * would be signed a second time, a CANCELLED one was abandoned on purpose and recorded as such, and a PROCESSING one
     * is held by a worker until its lease expires.
     */
    private fun requireManuallyRetryable(entry: TseSigningQueueRecord) {
        val leaseExpired = entry.signingStatus == TseSigningStatus.PROCESSING && processingLeaseExpired(entry)
        if (entry.signingStatus.canRetry() || leaseExpired) return
        throw PosException(
            code = PosErrorCode.TSE_OPERATION_REJECTED,
            httpStatus = HttpStatusCode.Conflict,
            message = "TSE signing queue entry ${entry.id} is ${entry.signingStatus} and cannot be retried",
        )
    }

    override suspend fun cancelEntry(
        queueEntryId: Long,
        employeeId: String,
        reason: String,
    ): TseSigningQueueDto.QueueEntryResponseDto {
        // Captured BEFORE the transaction. Abandoning a signature is request-backed — its only caller is
        // TseSigningQueueRoutes, taking the employee and the mandatory reason from an operator's
        // request — and the row it writes is the one an auditor most needs to tie back to that
        // request. MDC is thread-local, so reading it inside the transaction below can find nothing.
        val traceId = MDC.get(TRACE_ID_MDC_KEY)
        logger.info("Cancelling queue entry: $queueEntryId (by=$employeeId)")

        // M8: the outcome is a permanently unsigned Beleg, so it may not be unexplained.
        if (reason.isBlank()) {
            throw PosException(
                code = PosErrorCode.VALIDATION_FAILED,
                httpStatus = HttpStatusCode.BadRequest,
                message =
                    "A reason is required to abandon TSE signing — the Vorgang stays " +
                        "permanently unsigned (§146a AO).",
            )
        }

        return tx.run(write = true) {
            val entry =
                queueRepository.findById(queueEntryId)
                    ?: throw queueEntryNotFound(queueEntryId)

            val cancelled =
                queueRepository.cancel(queueEntryId)
                    ?: throw queueEntryNotFound(queueEntryId)

            statusWriter.write(entry.referenceId, entry.entityType, TseSigningStatus.CANCELLED)
            val now = currentTimeStamp()
            lateSigningRepository.markAbandoned(entry.entityType, entry.referenceId, now)
            // The TANR the Vorgang leaves open gets its explanation, in this transaction (follow-up 6(b)).
            openTanrExplainer.explainAbandoned(entry.entityType, entry.referenceId, now, reason)

            // Mirrors the TSE_QUEUE_SIGNED entry the success path writes. Abandoning a signature is
            // the more consequential of the two and previously left no trace whatsoever.
            //
            // NOT caught, and written in THIS transaction. The abandonment and its record are one act:
            // a cancel whose audit row could not be written must fail, so the entry stays queued and the
            // operator sees the error. Catching it here was worse than an unrecorded abandonment on
            // Postgres, where the failed INSERT aborts this transaction and pgjdbc turns the COMMIT into
            // a silent ROLLBACK — the operator was told the cancel worked while nothing, not even the
            // cancel, was written. A savepoint would keep the transaction usable, but would commit
            // exactly the unrecorded abandonment M8 exists to prevent.
            auditRows.insertTransactionAudit(TransactionAuditRows.build(cancelAudit(entry, employeeId, reason, traceId)))

            cancelled.toQueueEntryResponseDto()
        }
    }

    /** The M8 `TSE_QUEUE_CANCELLED` row: who abandoned which Vorgang's signature, and why. */
    private fun cancelAudit(
        entry: TseSigningQueueRecord,
        employeeId: String,
        reason: String,
        traceId: String?,
    ) = TransactionAuditEntry(
        employeeId = employeeId,
        employeeNumber = employeeId,
        authorizationType = "MANUAL",
        authorizingManagerId = employeeId,
        operation = TSE_QUEUE_CANCELLED,
        entityType = entry.entityType.name,
        entityId = entry.referenceId,
        entityName = "Nachsignieren abgebrochen ${entry.entityType} ${entry.referenceId}",
        deviceId = entry.clientId,
        reason = reason,
        metadata =
            mapOf(
                "queueEntryId" to entry.id.toString(),
                "processType" to entry.processType,
                "retryCount" to entry.retryCount.toString(),
            ),
        traceId = traceId,
    )

    override suspend fun isTseAvailable(): Boolean =
        try {
            tseSignClient.checkHealth()?.healthy == true
        } catch (e: Exception) {
            logger.warn("TSE availability check failed", e)
            false
        }

    override suspend fun cleanupOldEntries(olderThanDays: Int): Int {
        logger.info("Cleaning up queue entries older than $olderThanDays days")

        // The shop clock in the shop's zone, the clock that stamps created_at (follow-up 5).
        val zone = getTimeZone()
        val cutoffDate =
            currentTimeStamp()
                .toInstant(zone)
                .minus(olderThanDays.toLong(), DateTimeUnit.DAY, zone)
                .toLocalDateTime(zone)

        val deleted = tx.run(write = true) { queueRepository.deleteOldEntries(cutoffDate) }
        logger.info("Deleted $deleted old queue entries")
        return deleted
    }

    private fun queueEntryNotFound(id: Long): PosException =
        PosException(
            code = PosErrorCode.RESOURCE_NOT_FOUND,
            httpStatus = HttpStatusCode.NotFound,
            message = "TSE signing queue entry $id not found",
        )
}
