package org.example.project.features.salesinvoice.domain.models

import kotlinx.datetime.LocalDateTime
import org.example.project.core.domain.enums.salesinvoice.RevenueOrigin
import org.example.project.core.domain.enums.salesinvoice.SalesInvoiceStatus
import java.util.UUID

/**
 * A `sales_invoice` row as the record repository returns it: every column, foreign keys as ids. The column
 * families are grouped: [buyer] (`buyer_*`), [seller] (`seller_*`), [totals] (the nine money columns, scale 4)
 * and [tse] (the frozen `tse_*` snapshot of the bill's signature). [billId] is the till bill a from-bill invoice
 * snapshots, [precedingSalesInvoiceId] the invoice a 381 Gutschrift reverses, [documentId] the archived PDF.
 */
data class SalesInvoiceRecord(
    val id: Long,
    val shopId: Long,
    val invoiceNumber: String?,
    val status: SalesInvoiceStatus,
    val revenueOrigin: RevenueOrigin,
    val invoiceTypeCode: String,
    val precedingSalesInvoiceId: Long?,
    val billId: Long?,
    val debtorId: Long?,
    val buyer: SalesInvoiceParty,
    val seller: SalesInvoiceSellerSnapshot,
    val issueDate: LocalDateTime,
    val serviceDate: LocalDateTime,
    val dueDate: LocalDateTime?,
    val currency: String,
    val totals: SalesInvoiceTotals,
    val paymentTermsText: String?,
    val paymentReference: String?,
    val notes: String?,
    val tse: SalesInvoiceTseSnapshot,
    val issuedAt: LocalDateTime?,
    val issuedBy: UUID?,
    val cancelledAt: LocalDateTime?,
    val cancelledBy: UUID?,
    val cancellationReason: String?,
    val documentId: Long?,
    val createdAt: LocalDateTime,
    val updatedAt: LocalDateTime?,
)
