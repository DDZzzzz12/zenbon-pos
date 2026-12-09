package org.example.project.features.document.domain.mapper

import kotlinx.datetime.LocalDateTime

/**
 * The Storno an invoice takes part in, from either side (T9-19): the cancelled original, the correction
 * that cancels it, the reason (the correction's booking text) and when (the correction's `created_at`).
 * Who did it is in the audit trail.
 */
data class InvoiceStornoPair(
    val originalId: Long,
    val correctionId: Long,
    val reason: String?,
    val cancelledAt: LocalDateTime,
)
