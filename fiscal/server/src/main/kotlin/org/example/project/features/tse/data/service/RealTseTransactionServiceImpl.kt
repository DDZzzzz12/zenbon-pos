/**
 * Production implementation of TSE Transaction Service for German fiscal compliance.
 *
 * Provides integration with real TSE (Technical Security Element) hardware
 * via the configured [TseSignProvider] (local or remote). All errors are
 * surfaced as [PosException] (B1 amendment) — see the cross-walk table in
 * `docs/superpowers/plans/2026-05-04-poserror-tse-migration.md`.
 *
 * Architecture:
 * - Main Server (this) → TseSignProvider → (Local|Remote) → TSE Hardware
 *
 * @since 1.0.0
 * @author Generated with Claude Code
 */
package org.example.project.features.tse.data.service

import io.ktor.http.HttpStatusCode
import org.example.project.core.domain.enums.tse.TseEntityType
import org.example.project.core.error.PosErrorCode
import org.example.project.features.tse.domain.models.TseTransactionRecord
import org.example.project.features.tse.domain.provider.TseSignProvider
import org.example.project.features.tse.domain.service.TseTransactionService
import org.example.project.infrastructure.errors.PosException
import org.slf4j.LoggerFactory

class RealTseTransactionServiceImpl(
    private val tseSignClient: TseSignProvider,
    private val signer: TseVorgangSigner,
) : TseTransactionService {
    private val logger = LoggerFactory.getLogger(RealTseTransactionServiceImpl::class.java)

    init {
        // Check TSE server connection on service startup
        checkTseServerConnection()
    }

    override suspend fun signTransaction(
        processType: String,
        processData: String,
        referenceId: String,
        clientId: String,
        entityType: TseEntityType,
    ): TseTransactionRecord? {
        logger.info("Signing TSE transaction: processType=$processType, $entityType $referenceId")
        ensureTseReachable()
        return signer.sign(TseSignRequest(referenceId, entityType, processType, processData, clientId))
    }

    /**
     * Verifies the TSE provider is reachable; otherwise probes once and throws if still down.
     * Preserves pre-migration behavior of calling `checkHealth()` once before failing hard.
     */
    private suspend fun ensureTseReachable() {
        if (!tseSignClient.isConnected()) {
            tseSignClient.checkHealth()
            if (!tseSignClient.isConnected()) {
                logger.error("TSE server not reachable")
                throw PosException(
                    code = PosErrorCode.TSE_UNREACHABLE,
                    httpStatus = HttpStatusCode.ServiceUnavailable,
                    message = "TSE Server is unavailable",
                )
            }
        }
    }

    /** Checks if the TSE server is reachable and updates connection state. */
    private fun checkTseServerConnection() {
        logger.info("Checking TSE server connection...")
        kotlinx.coroutines.runBlocking {
            tseSignClient.checkHealth()
            if (tseSignClient.isConnected()) {
                logger.info("TSE server connected: mode=${tseSignClient.getCachedMode()}")
            } else {
                logger.warn("TSE server not reachable")
            }
        }
    }
}
