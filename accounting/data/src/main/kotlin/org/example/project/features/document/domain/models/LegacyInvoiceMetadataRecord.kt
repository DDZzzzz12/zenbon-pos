package org.example.project.features.document.domain.models

import kotlinx.datetime.LocalDateTime
import java.math.BigDecimal

/**
 * One `document_invoice_metadata` row, all 46 columns; [documentId] is `pdf_document_id`. The table is frozen
 * legacy: read-only, written nowhere. Amounts and rates are at the column scale (2), [exchangeRate] at 6.
 */
data class LegacyInvoiceMetadataRecord(
    val id: Long,
    val documentId: Long,
    val vendorName: String?,
    val invoiceNumber: String?,
    val invoiceDate: LocalDateTime?,
    val dueDate: LocalDateTime?,
    val netAmount: BigDecimal?,
    val grossAmount: BigDecimal?,
    val taxAmount: BigDecimal?,
    val taxRate: BigDecimal?,
    val currency: String,
    val iban: String?,
    val paymentReference: String?,
    val supplierCity: String?,
    val vatId: String?,
    val accountNo: String?,
    val bpAccountNo: String?,
    val deliveryDate: LocalDateTime?,
    val bookingText: String?,
    val taxLineItemsJson: String?,
    val lineItemsJson: String?,
    val paymentDetailsJson: String?,
    val discountTermsJson: String?,
    val invoiceType: String?,
    val draweeNo: String?,
    val orderId: String?,
    val supplierStreet: String?,
    val supplierZip: String?,
    val supplierCountry: String?,
    val supplierPhone: String?,
    val supplierEmail: String?,
    val shipToCountry: String?,
    val shipFromCountry: String?,
    val paymentConditionsText: String?,
    val paidAt: LocalDateTime?,
    val paymentDunningBlock: Boolean,
    val costCategoryId: String?,
    val costCategoryId2: String?,
    val costAmount: BigDecimal?,
    val exchangeRate: BigDecimal?,
    val euTaxRate: BigDecimal?,
    val buCode: String?,
    val typeOfReceivable: String?,
    val deliveryDateStart: LocalDateTime?,
    val deliveryDateEnd: LocalDateTime?,
    val additionalInfoJson: String?,
)
