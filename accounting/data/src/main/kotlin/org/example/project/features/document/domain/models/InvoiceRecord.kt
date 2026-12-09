package org.example.project.features.document.domain.models

import kotlinx.datetime.LocalDateTime
import java.math.BigDecimal

/**
 * One `invoice` row, every column, as `InvoiceRecordRepository` reads it.
 *
 * [sourceDocumentId] is null for a bare XRechnung without a Beleg. [supplierId] is the creditor link,
 * written only when unlinked. [contractId] is read, never written. [openAmount] is the residual at scale 4,
 * written by the allocation code and by the Storno settlement. [updatedAt] is stamped by a header or child
 * replacement, never by a booking write, a creditor link or the review stamp.
 */
data class InvoiceRecord(
    val id: Long,
    val sourceDocumentId: Long?,
    val supplierId: Long?,
    val contractId: Long?,
    val header: InvoiceHeader,
    val openAmount: BigDecimal?,
    val createdAt: LocalDateTime,
    val updatedAt: LocalDateTime?,
    val reviewedAt: LocalDateTime?,
)
