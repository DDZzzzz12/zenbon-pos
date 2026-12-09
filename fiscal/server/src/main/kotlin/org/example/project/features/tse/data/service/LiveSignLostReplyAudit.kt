package org.example.project.features.tse.data.service

import org.example.project.core.domain.enums.tse.TseFailureBehavior
import org.example.project.core.error.PosErrorCode
import org.example.project.features.audit.domain.service.TransactionAuditService
import org.example.project.features.tse.domain.TseSignOutcome
import org.slf4j.LoggerFactory
import kotlin.coroutines.cancellation.CancellationException

/**
 * The `TSE_POSSIBLE_DOUBLE_SIGN` row of a live signing (order, bill, cancellation, Kassenbuch entry) whose TSE answer was lost after
 * the request reached the device (`TSE_COMMUNICATION_TIMEOUT`, follow-up 6(c)). The device may already hold a
 * signature for the Vorgang, and a late signing may produce a second one under a new TANR; the row lets an auditor
 * explain that TANR, as the queue's row of the same name does for a lost answer during a late signing. Written in
 * either failure behaviour: under FAIL the sale is refused, but the device may still hold the signature.
 *
 * Best effort: a failed audit write is logged and never fails the sale.
 */
class LiveSignLostReplyAudit(
    private val transactionAudit: TransactionAuditService,
) {
    private val logger = LoggerFactory.getLogger(LiveSignLostReplyAudit::class.java)

    suspend fun recordIfLost(
        vorgang: LostReplyVorgang,
        outcome: TseSignOutcome,
        failureBehavior: TseFailureBehavior,
    ) {
        val failed = outcome as? TseSignOutcome.Failed ?: return
        if (failed.error.code != PosErrorCode.TSE_COMMUNICATION_TIMEOUT) return
        try {
            transactionAudit.logTransaction(
                employeeId = "SYSTEM",
                employeeNumber = "SYSTEM",
                authorizationType = "AUTOMATIC",
                authorizingManagerId = "SYSTEM",
                operation = TseSigningQueueServiceImpl.TSE_POSSIBLE_DOUBLE_SIGN,
                entityType = vorgang.entityType.name,
                entityId = vorgang.referenceId,
                entityName = "Live-Signierung ${vorgang.entityType} ${vorgang.referenceId}",
                deviceId = vorgang.clientId,
                reason =
                    "TSE response lost during the live signing; the device may hold a signature for this Vorgang, " +
                        "and a late signing may produce a second one",
                metadata =
                    mapOf(
                        "processType" to vorgang.processType,
                        "failureBehavior" to failureBehavior.name,
                    ),
            )
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            logger.error(
                "Audit log FAILED for ${TseSigningQueueServiceImpl.TSE_POSSIBLE_DOUBLE_SIGN} live ${vorgang.entityType} " +
                    "${vorgang.referenceId} — the duplicate risk is now UNRECORDED",
                e,
            )
        }
    }
}
