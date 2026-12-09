package org.example.project.features.allocation.domain.models

import kotlinx.datetime.LocalDateTime

/**
 * What an allocation row shows of its target besides the id: the incoming or outgoing invoice's number, or the
 * instalment's contract name and due date. Every field is null when the allocation has no such target.
 */
data class AllocationTargetLabels(
    val invoiceNumber: String?,
    val salesInvoiceNumber: String?,
    val contractName: String?,
    val instalmentDueDate: LocalDateTime?,
)
