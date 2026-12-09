package org.example.project.features.tse.data.service

import io.ktor.http.HttpStatusCode
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import org.example.project.core.domain.dto.tse.TseDto
import org.example.project.core.domain.enums.setup.TseMode
import org.example.project.core.domain.enums.tse.TseExplanationCategory
import org.example.project.core.domain.enums.tse.TseExplanationSource
import org.example.project.core.error.PosErrorCode
import org.example.project.db.Transactor
import org.example.project.features.audit.domain.service.TransactionAuditService
import org.example.project.features.tse.domain.models.NewTseExplanation
import org.example.project.features.tse.domain.models.NewTseTransaction
import org.example.project.features.tse.domain.models.TseTransactionRecord
import org.example.project.features.tse.domain.models.TseTransactionResult
import org.example.project.features.tse.domain.models.TseTransactionState
import org.example.project.features.tse.domain.provider.TseSignProvider
import org.example.project.features.tse.domain.repository.TseExplanationRepository
import org.example.project.features.tse.domain.repository.TseTransactionRepository
import org.example.project.infrastructure.errors.PosException
import org.example.project.utils.formatter.TseSerialFormat
import org.example.project.utils.formatter.currentTimeStamp
import org.example.project.utils.formatter.serialHex
import org.slf4j.LoggerFactory

/**
 * The only code that writes a Vorgang's `tse_transaction` row (E2E R2-7, E1, E2; design
 * 2026-09-22 §4.1).
 *
 * NORMAL mode: start → commit STARTED → finish → commit FINISHED, with no database transaction
 * open while the device works. A retry finds the STARTED row by ([TseSignRequest.referenceId],
 * [TseSignRequest.entityType]) and finishes the same TANR, so a failed write no longer throws a
 * signature away. If the device has already closed that TANR, the row is SUPERSEDED and the
 * Vorgang is signed once more under a new TANR, which is the retry TR-03153-1 §9.4 prescribes.
 *
 * Every row write runs in its own short transaction under [NonCancellable]: a caller cancelled
 * while the device answered still gets the TANR (STARTED) or the signature (FINISHED) recorded, so
 * the continuity analyzer never sees a gap and no later attempt signs the Vorgang twice. A
 * cancellation is honoured before each device call instead: a cancelled caller never starts,
 * finishes or quick-signs a transaction. After a FINISHED write the signed record is returned even
 * to a cancelled caller, so that caller can still link it under its own [NonCancellable] write.
 *
 * A stored TANR is only ever finished on a device we can identify AS the one that opened it. A
 * replacement TSE restarts its counter at 1, so a stored number is very likely OPEN on a new
 * device, belonging to somebody else's Vorgang; finishing it would write this Vorgang's process
 * data into that transaction, permanently, in write-once memory. Before finishing a RESUMED row the
 * signer therefore requires [TseDeviceInfoCache.lastSeenSerialHex] to be known AND to match the
 * row: an unknown identity (nothing has identified the device since this process started) is
 * treated as unsafe, not as permission. The cost is one superseded, explained TANR after a restart
 * in which nothing read the device; `LocalTseAdminProvider.getInfo` — the status screen's own call
 * — fills the cache without signing, so the ordinary restart still resumes on the original TANR.
 *
 * After the finish returns, the answer is checked against the row again (number and serial). That
 * is detection, not prevention: by then the device has already closed whatever transaction it
 * closed, and all the signer can still do is refuse to STORE a foreign signature and sign the
 * Vorgang again under a new number.
 *
 * SIMULATION mode quick-signs in one step: a simulated start numbers transactions by epoch
 * second, so two sales in one second would collide on (serial, TANR). Simulation rows carry no
 * fiscal weight.
 */
class TseVorgangSigner(
    private val provider: TseSignProvider,
    private val repository: TseTransactionRepository,
    private val auditService: TransactionAuditService,
    private val explanations: TseExplanationRepository,
    private val tx: Transactor,
) {
    private val logger = LoggerFactory.getLogger(TseVorgangSigner::class.java)

    companion object {
        /** Audit operation for a TANR the device closed without the till recording its finish. */
        const val TSE_TRANSACTION_SUPERSEDED = "TSE_TRANSACTION_SUPERSEDED"
    }

    suspend fun sign(request: TseSignRequest): TseTransactionRecord {
        // A PosException, not check()/IllegalStateException: no call site catches the latter, so a
        // future regression would escape as a 500 AFTER the sale committed instead of taking the
        // "queue for Nachsignierung" path every caller already has for TSE_SIGNING_FAILED.
        // The transactor knows the calling thread's open transaction on every engine.
        if (tx.isInTransaction()) {
            throw PosException(
                code = PosErrorCode.TSE_SIGNING_FAILED,
                httpStatus = HttpStatusCode.ServiceUnavailable,
                message =
                    "TSE signing must not run inside a database transaction: the signature would only " +
                        "persist if the whole transaction commits (E2E R2-7)",
            )
        }
        val current =
            persisting {
                repository.findCurrentByReference(request.referenceId, request.entityType.name)
                    ?: repository.findLegacySigned(request.referenceId, request.processType, request.processData)
            }
        if (current != null && current.state == TseTransactionState.FINISHED) {
            logger.warn("TSE: ${request.entityType} ${request.referenceId} already signed (TANR ${current.transactionNumber}); adopting it")
            return current
        }
        if (provider.getCachedMode() == "SIMULATION") {
            // A NORMAL→SIMULATION switch can leave a STARTED row behind. Quick-signing would then
            // add a SECOND live row for this Vorgang, which `tse_transaction_one_live_per_vorgang`
            // refuses on PostgreSQL — failing every retry forever. The stranded row is superseded
            // first: its TANR stays on file and is exported with its explanation.
            if (current != null) {
                supersede(request, current, TseSupersedeCause.SIMULATION, "TSE switched to SIMULATION mode before this TANR was finished")
            }
            return signSimulated(request)
        }
        return if (current != null) {
            finishOrSupersede(request, current, allowRestart = true, resumed = true)
        } else {
            startAndFinish(request, allowRestart = true)
        }
    }

    private suspend fun startAndFinish(
        request: TseSignRequest,
        allowRestart: Boolean,
    ): TseTransactionRecord {
        beforeDeviceCall()
        val start = provider.startTransaction(request.processType, request.clientId)
        TseDeviceInfoCache.recordSerial(start.serialNumber)
        val started =
            persisting { isRetry ->
                insertOnce(
                    isRetry,
                    NewTseTransaction(
                        tseSerialNumber = TseSerialFormat.normalizeToHex(start.serialNumber),
                        transactionNumber = start.transactionNumber,
                        processType = request.processType,
                        processDataHash = null,
                        signature = null,
                        startTime = currentTimeStamp(),
                        clientId = request.clientId,
                        tseMode = TseMode.NORMAL,
                        tseStartTimestamp = TseTimestampNormalizer.toEpochSeconds(start.timestamp),
                        referenceId = request.referenceId,
                        entityType = request.entityType.name,
                        state = TseTransactionState.STARTED,
                        logTimeFormat = TseDeviceInfoCache.logTimeFormat,
                    ),
                )
            }
        logger.info("TSE: ${request.entityType} ${request.referenceId} started as TANR ${start.transactionNumber}")
        // Not `resumed`: this call opened the transaction on the attached device a moment ago, so
        // the device it must be finished on is known by construction.
        return finishOrSupersede(request, started, allowRestart, resumed = false)
    }

    private suspend fun finishOrSupersede(
        request: TseSignRequest,
        started: TseTransactionRecord,
        allowRestart: Boolean,
        resumed: Boolean,
    ): TseTransactionRecord {
        val tanr = requireNotNull(started.transactionNumber) { "STARTED TSE transaction ${started.id} has no TANR" }

        // PREVENT (fix A): a stored TANR belongs to the device that issued it, and a RESUMED row is
        // only safe to finish on a device we can identify as that one. Both "a different device is
        // attached" and "no device identity is known yet" take the supersede-and-resign path:
        // starting a fresh transaction on the attached device is always safe, while finishing a
        // stored number on an unknown device can permanently close a stranger's transaction.
        unsafeToFinishReason(started, resumed)?.let { (cause, reason) ->
            logger.error("TSE: $reason")
            return supersedeAndResign(request, started, cause, reason, allowRestart, notOpen(reason))
        }

        beforeDeviceCall()
        val result =
            try {
                provider.finishTransaction(tanr, request.processData, request.clientId, request.processType)
            } catch (e: PosException) {
                if (e.code != PosErrorCode.TSE_TRANSACTION_NOT_OPEN) throw e
                return supersedeAndResign(request, started, TseSupersedeCause.NOT_OPEN, e.message ?: e.code.name, allowRestart, e)
            }
        TseDeviceInfoCache.recordSerial(result.serialNumber)

        // DETECT (fix A): the answer must come from the device the row names, for the number we
        // asked to close. Writing a foreign signature onto this row would attribute one device's
        // signature to another's serial — unverifiable for an auditor, and it would hide that some
        // other Vorgang's transaction was just closed with our data.
        foreignAnswerReason(started, tanr, result)?.let { reason ->
            logger.error("TSE: $reason")
            return supersedeAndResign(request, started, TseSupersedeCause.FOREIGN_ANSWER, reason, allowRestart, notOpen(reason))
        }

        return persisting {
            repository.recordResult(
                started.id,
                TseTransactionResult(
                    processDataHash = request.processData,
                    signature = result.signature,
                    endTime = currentTimeStamp(),
                    tseTimestamp = TseTimestampNormalizer.toEpochSeconds(result.timestamp),
                    signatureCounter = result.signatureCounter,
                    signatureAlgorithm = result.signatureAlgorithm,
                    publicKey = result.publicKey,
                    certificate = result.certificate,
                    state = TseTransactionState.FINISHED,
                ),
            ) ?: error("TSE transaction ${started.id} vanished before its finish was recorded")
        }
    }

    /**
     * Why [started]'s transaction number must NOT be handed to the attached device (the cause and the
     * log text), or null when finishing it is safe.
     *
     * Only [resumed] rows are at risk: a row this call just started was opened on the attached
     * device moments ago. For a resumed one the device must be IDENTIFIED — an unknown identity is
     * the likeliest shape of the very failure this guards (the TSE died mid-signing, was swapped,
     * and the server restarted), so it is refused rather than assumed benign. A row that names no
     * device at all cannot be checked either way and is refused for the same reason.
     */
    private fun unsafeToFinishReason(
        started: TseTransactionRecord,
        resumed: Boolean,
    ): Pair<TseSupersedeCause, String>? {
        if (!resumed) return null
        // serialHex(), not the raw column: a row written before V82 may hold the device's Base64
        // serial, and comparing that against the cache's hex would read as "a different device".
        val opened =
            started.serialHex()
                ?: return TseSupersedeCause.DEVICE_UNIDENTIFIED to
                    "TANR ${started.transactionNumber} records no TSE serial, so the device that opened it is unknown"
        val attached =
            TseDeviceInfoCache.lastSeenSerialHex
                ?: return TseSupersedeCause.DEVICE_UNIDENTIFIED to
                    "device identity unknown after restart: TANR ${started.transactionNumber} was opened on TSE " +
                    "$opened and nothing has identified the attached device this run"
        if (attached.equals(opened, ignoreCase = true)) return null
        return TseSupersedeCause.OTHER_DEVICE to
            "TANR ${started.transactionNumber} was opened on TSE $opened but TSE $attached is attached now; " +
            "finishing it could close another Vorgang's transaction"
    }

    /** The finish reply does not answer for [tanr] on [started]'s device — see the call site. */
    private fun foreignAnswerReason(
        started: TseTransactionRecord,
        tanr: Long,
        result: TseDto.SignResultDto,
    ): String? {
        if (result.transactionNumber != tanr) {
            return "TSE answered for TANR ${result.transactionNumber} but TANR $tanr was asked to finish"
        }
        val answered = TseSerialFormat.normalizeToHex(result.serialNumber)
        val opened = started.serialHex()
        if (opened != null && answered != null && !answered.equals(opened, ignoreCase = true)) {
            return "TANR $tanr was opened on TSE $opened but the finish was answered by TSE $answered"
        }
        return null
    }

    private fun notOpen(reason: String) = PosException(PosErrorCode.TSE_TRANSACTION_NOT_OPEN, HttpStatusCode.Conflict, reason)

    /**
     * Supersedes [started] and signs the Vorgang once more under a new TANR on the current device
     * — the retry TR-03153-1 §9.4 prescribes. [cause] is what the caller gets when a restart is not
     * allowed (a replacement that failed the same way), so the failure is never swallowed.
     */
    private suspend fun supersedeAndResign(
        request: TseSignRequest,
        started: TseTransactionRecord,
        supersedeCause: TseSupersedeCause,
        reason: String,
        allowRestart: Boolean,
        cause: PosException,
    ): TseTransactionRecord {
        supersede(request, started, supersedeCause, reason)
        if (!allowRestart) throw cause
        val replacement = startAndFinish(request, allowRestart = false)
        persisting { repository.linkReplacement(started.id, replacement.id) }
        return replacement
    }

    private suspend fun supersede(
        request: TseSignRequest,
        started: TseTransactionRecord,
        cause: TseSupersedeCause,
        reason: String,
    ) {
        persisting { isRetry ->
            // Mark and explanation commit together, so a repeat after a lost commit acknowledgement finds the row
            // SUPERSEDED and must not explain the TANR a second time.
            if (isRetry && repository.findById(started.id)?.state == TseTransactionState.SUPERSEDED) return@persisting
            repository.markSuperseded(started.id)
            // The superseded row stays in `tse_transaction`, so the continuity analyzer never sees
            // this TANR as a gap. The entry is written for the register itself: it records, at the
            // moment it happened and without an operator having to reconstruct it later, WHY this
            // number carries no completed Vorgang — evidence for the Verfahrensdokumentation and
            // for an auditor reading the TSE export beside our records (AEAO § 146a Nr. 1.15.1,
            // Swissbit AGD §5.2). Row and explanation land in one transaction, so neither can
            // exist alone.
            val serial = started.serialHex()
            val tanr = started.transactionNumber
            if (serial != null && tanr != null) {
                explanations.insert(
                    NewTseExplanation(
                        tseSerialHex = serial,
                        tanrFrom = tanr,
                        tanrTo = tanr,
                        category = TseExplanationCategory.SUPERSEDED,
                        text = cause.explanationText(tanr),
                        source = TseExplanationSource.SYSTEM,
                        createdByEmployeeId = null,
                        supersedesId = null,
                    ),
                )
            }
        }
        logger.warn(
            "TSE: TANR ${started.transactionNumber} of ${request.entityType} ${request.referenceId} " +
                "cannot be finished as recorded; superseding it ($reason)",
        )
        try {
            // Best effort, but under NonCancellable like the row and explanation above: a caller cancelled now must
            // not leave a superseded TANR without its audit row. The next device call still honours the cancellation.
            withContext(NonCancellable) {
                auditService.logTransaction(
                    employeeId = "SYSTEM",
                    employeeNumber = "SYSTEM",
                    authorizationType = "AUTOMATIC",
                    authorizingManagerId = "SYSTEM",
                    operation = TSE_TRANSACTION_SUPERSEDED,
                    entityType = request.entityType.name,
                    entityId = request.referenceId,
                    entityName = "TSE-Transaktion ${started.transactionNumber} ersetzt",
                    deviceId = request.clientId,
                    reason = "TSE transaction ${started.transactionNumber} could not be finished as recorded: $reason",
                    fiscalRecordId = started.id.toString(),
                    metadata =
                        mapOf(
                            "tseTransactionNumber" to started.transactionNumber.toString(),
                            // Which device opened the TANR is identity, not display — the canonical form.
                            "tseSerialNumber" to (started.serialHex() ?: ""),
                        ),
                )
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            logger.error("Audit log FAILED for $TSE_TRANSACTION_SUPERSEDED ${request.entityType} ${request.referenceId}", e)
        }
    }

    private suspend fun signSimulated(request: TseSignRequest): TseTransactionRecord {
        beforeDeviceCall()
        val result = provider.quickSign(request.processType, request.processData, request.clientId)
        return persisting { isRetry ->
            val created =
                insertOnce(
                    isRetry,
                    NewTseTransaction(
                        tseSerialNumber = TseSerialFormat.normalizeToHex(result.serialNumber),
                        transactionNumber = result.transactionNumber,
                        processType = request.processType,
                        processDataHash = request.processData,
                        signature = result.signature,
                        startTime = currentTimeStamp(),
                        clientId = request.clientId,
                        tseMode = TseMode.SIMULATION,
                        tseStartTimestamp = TseTimestampNormalizer.toEpochSeconds(result.startTimestamp),
                        referenceId = request.referenceId,
                        entityType = request.entityType.name,
                        state = TseTransactionState.FINISHED,
                        logTimeFormat = TseDeviceInfoCache.logTimeFormat,
                    ),
                )
            repository.recordResult(
                created.id,
                TseTransactionResult(
                    processDataHash = request.processData,
                    signature = result.signature,
                    endTime = currentTimeStamp(),
                    tseTimestamp = TseTimestampNormalizer.toEpochSeconds(result.timestamp),
                    signatureCounter = result.signatureCounter,
                    signatureAlgorithm = result.signatureAlgorithm,
                    publicKey = result.publicKey,
                    certificate = result.certificate,
                ),
            ) ?: error("TSE transaction ${created.id} vanished before its signature was recorded")
        }
    }

    /**
     * A cancelled caller never reaches the device. The row writes are not cancellable (see [persisting]), so this
     * is where a cancellation that arrived meanwhile takes effect, before the next transaction is started, finished
     * or quick-signed.
     */
    private suspend fun beforeDeviceCall() = currentCoroutineContext().ensureActive()

    /**
     * The row [new] of this Vorgang: inserted, or on a repeat ([isRetry]) the row an earlier attempt already
     * committed with its acknowledgement lost, recognised by the same serial and TANR. Upgraded installs may lack the
     * unique indexes that would refuse the duplicate, so the check is made here.
     */
    private fun insertOnce(
        isRetry: Boolean,
        new: NewTseTransaction,
    ): TseTransactionRecord {
        if (isRetry) {
            val referenceId = requireNotNull(new.referenceId)
            val entityType = requireNotNull(new.entityType)
            val committed =
                repository.findCurrentByReference(referenceId, entityType)?.takeIf {
                    it.tseSerialNumber == TseSerialFormat.normalizeToHex(new.tseSerialNumber) &&
                        it.transactionNumber == new.transactionNumber
                }
            if (committed != null) return committed
        }
        return repository.insert(new)
    }

    /**
     * Runs [block] in its own short write transaction under [NonCancellable], repeating only the database write after
     * a transient SQL failure ([TseRowWrites]): a row that follows a device answer is written even when the caller was
     * cancelled meanwhile, and one dropped connection does not throw away a signature the device already gave. A
     * database failure that outlasts the repeats becomes TSE_SIGNING_FAILED, so every call site takes its existing
     * "queue for Nachsignierung" path instead of escaping as a 500 after the device signed (E2).
     */
    private suspend fun <T> persisting(block: (isRetry: Boolean) -> T): T =
        try {
            TseRowWrites.write(tx, block)
        } catch (e: CancellationException) {
            throw e
        } catch (e: PosException) {
            throw e
        } catch (e: Exception) {
            throw PosException(
                code = PosErrorCode.TSE_SIGNING_FAILED,
                httpStatus = HttpStatusCode.ServiceUnavailable,
                message = "TSE signing could not be recorded: ${e.message}",
                cause = e,
            )
        }
}
