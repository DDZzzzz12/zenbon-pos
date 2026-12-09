/**
 * Disabled implementation of TSE Transaction Service for non-German markets.
 *
 * Provides a minimal TSE implementation for markets that do not require
 * German fiscal compliance: signing returns null (no-op).
 *
 * @since 1.0.0
 */
package org.example.project.features.tse.data.service

import org.example.project.core.domain.enums.tse.TseEntityType
import org.example.project.features.tse.domain.models.TseTransactionRecord
import org.example.project.features.tse.domain.service.TseTransactionService
import org.slf4j.LoggerFactory

class DisabledTseTransactionServiceImpl : TseTransactionService {
    private val logger = LoggerFactory.getLogger(DisabledTseTransactionServiceImpl::class.java)

    init {
        logger.info("TSE Transaction Service initialized in DISABLED mode - no TSE operations will be performed")
    }

    override suspend fun signTransaction(
        processType: String,
        processData: String,
        referenceId: String,
        clientId: String,
        entityType: TseEntityType,
    ): TseTransactionRecord? {
        logger.debug("TSE disabled - quick sign not performed for processType=$processType, referenceId=$referenceId")
        return null
    }
}
