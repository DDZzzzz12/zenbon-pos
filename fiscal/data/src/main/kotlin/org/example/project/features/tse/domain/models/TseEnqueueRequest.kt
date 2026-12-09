package org.example.project.features.tse.domain.models

import org.example.project.core.domain.enums.tse.TseEntityType
import org.example.project.core.domain.enums.tse.TseLateSigningReason

/**
 * What `TseSigningQueueService.enqueue` takes, as one value: the Vorgang to sign later, why it could not be signed
 * now ([reason], [reasonText], recorded permanently in `tse_late_signing`), and the vestigial
 * [openTseTransactionNumber] (TSER-12).
 */
data class TseEnqueueRequest(
    val referenceId: String,
    val entityType: TseEntityType,
    val processType: String,
    val processData: String,
    val clientId: String,
    val reason: TseLateSigningReason,
    val reasonText: String,
    val openTseTransactionNumber: Long? = null,
)
