package org.example.project.features.tse.domain.models

import org.example.project.core.domain.enums.tse.TseEntityType

/**
 * A signing-queue entry before it is stored: the repository stores it PENDING, retry 0 of 10, created now.
 * [openTseTransactionNumber] is vestigial (TSER-12).
 */
data class NewTseSigningQueueEntry(
    val referenceId: String,
    val entityType: TseEntityType,
    val processType: String,
    val processData: String,
    val clientId: String,
    val priority: Int = 5,
    val openTseTransactionNumber: Long? = null,
)
