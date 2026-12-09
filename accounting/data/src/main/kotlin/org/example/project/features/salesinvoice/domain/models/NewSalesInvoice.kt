package org.example.project.features.salesinvoice.domain.models

import kotlinx.datetime.LocalDateTime
import org.example.project.core.domain.enums.salesinvoice.RevenueOrigin

/**
 * A new `DRAFT` invoice with its children, written in one call: the header, then [lines], [vatRows] and
 * [allowances] in list order. No number, status, issue or cancellation stamp — only issuing sets those.
 */
data class NewSalesInvoice(
    val shopId: Long,
    val revenueOrigin: RevenueOrigin,
    val buyer: SalesInvoiceParty,
    val issueDate: LocalDateTime,
    val serviceDate: LocalDateTime,
    val invoiceTypeCode: String = "380",
    val billId: Long? = null,
    val debtorId: Long? = null,
    val precedingSalesInvoiceId: Long? = null,
    val seller: SalesInvoiceSellerSnapshot = SalesInvoiceSellerSnapshot(),
    val dueDate: LocalDateTime? = null,
    val currency: String = "EUR",
    val totals: SalesInvoiceTotals = SalesInvoiceTotals(),
    val paymentTermsText: String? = null,
    val notes: String? = null,
    val tse: SalesInvoiceTseSnapshot = SalesInvoiceTseSnapshot(),
    val lines: List<NewSalesInvoiceLine> = emptyList(),
    val vatRows: List<NewSalesInvoiceVatRow> = emptyList(),
    val allowances: List<NewSalesInvoiceAllowance> = emptyList(),
)
