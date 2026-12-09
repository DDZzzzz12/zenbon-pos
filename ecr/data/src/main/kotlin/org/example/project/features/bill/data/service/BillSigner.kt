package org.example.project.features.bill.data.service

import io.ktor.http.HttpStatusCode
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import org.example.project.core.domain.enums.tse.TseEntityType
import org.example.project.core.domain.enums.tse.TseSigningStatus
import org.example.project.core.error.PosErrorCode
import org.example.project.db.Transactor
import org.example.project.features.bill.domain.models.BillSigning
import org.example.project.features.bill.domain.models.SignOrQueueResult
import org.example.project.features.bill.domain.repository.BillRepository
import org.example.project.features.bill.domain.service.SaleSigningGateway
import org.example.project.features.bill.domain.service.SaleSigningKind
import org.example.project.features.bill.domain.service.SaleSigningRequest
import org.example.project.infrastructure.errors.PosException
import org.slf4j.LoggerFactory

/**
 * The signing of every committed bill write (sale, Storno, Neubuchung), in two transactions around the TSE call.
 *
 * [signOrQueue] runs the attempt with no transaction open, then records its outcome on the bill row in its own write
 * transaction, and queues the Beleg for Nachsignierung when the TSE failure policy says so. From the moment the
 * attempt returned, the outcome is written under [NonCancellable]: a caller cancelled now still gets the signed TSE
 * transaction linked (else the bill would stay `PENDING` without one, and `TsePendingSweeper` would sign it a second
 * time); the cancellation reaches the caller once the link is recorded. A cancellation during the attempt propagates
 * before any write. The fiscal/registration guard ran before the bill was written (`requireSigningTerminal`), so
 * nothing here can roll a bill back.
 *
 * It lives in `:ecr-data` (beside [BillSigning] and the ports it calls) so that accounting's till clearing bill signs
 * through it too: one bill signing path for every Kassenbeleg.
 */
class BillSigner(
    private val tx: Transactor,
    private val bills: BillRepository,
    private val saleSigning: SaleSigningGateway,
) {
    private val logger = LoggerFactory.getLogger(BillSigner::class.java)

    /**
     * Signs [signing] or queues it, and records the outcome on its bill. Under the FAIL policy throws 503
     * `TSE_SIGNING_FAILED` after the outcome was recorded; the bill stays committed.
     */
    suspend fun signOrQueue(signing: BillSigning): SignOrQueueResult {
        val request = requestOf(signing)
        val decision = saleSigning.attempt(request)
        val logNoun = if (signing.isReversal) "reversal" else "bill"

        withContext(NonCancellable) {
            tx.run(write = true) { bills.recordSigning(signing.billId, decision.transaction?.id, decision.status) }
            if (decision.enqueue) {
                try {
                    saleSigning.enqueue(request, decision)
                } catch (eq: PosException) {
                    logger.error("${signing.logTag}: failed to queue $logNoun ${signing.billNumber}: code=${eq.code} msg=${eq.message}", eq)
                    tx.run(write = true) { bills.recordSigning(signing.billId, null, TseSigningStatus.PENDING) }
                }
            }
        }

        decision.rethrow?.let {
            logger.error("${signing.logTag}: TSE signing failed for $logNoun ${signing.billNumber}, FAIL mode", it)
            val subject = if (signing.isReversal) "reversal bill" else "bill"
            throw PosException(
                PosErrorCode.TSE_SIGNING_FAILED,
                HttpStatusCode.ServiceUnavailable,
                "TSE signing failed for $subject ${signing.billNumber}",
            )
        }

        return SignOrQueueResult(signed = decision.transaction != null, enqueued = decision.enqueue)
    }

    private fun requestOf(signing: BillSigning) =
        SaleSigningRequest(
            kind = SaleSigningKind.RECEIPT,
            processData = signing.processData,
            referenceId = signing.billId.toString(),
            clientId = signing.clientId,
            // Every bill write — a reversal too — is a BILL: the CANCELLATION consumer parses the reference as
            // OrderItem ids and would never link a storno Beleg — leaving it permanently „TSE-Signierung ausstehend"
            // after Nachsignieren (audit H9).
            entityType = TseEntityType.BILL,
        )
}
