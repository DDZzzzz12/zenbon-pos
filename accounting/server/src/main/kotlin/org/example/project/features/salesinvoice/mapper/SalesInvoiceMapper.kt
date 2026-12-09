package org.example.project.features.salesinvoice.mapper

import org.example.project.core.domain.dto.salesinvoice.SalesInvoiceDto
import org.example.project.features.salesinvoice.domain.models.SalesInvoiceAggregate
import org.example.project.features.salesinvoice.domain.models.SalesInvoiceRecord
import org.example.project.utils.formatter.toExactDecimalString

/**
 * Record → wire. Pure: the aggregate carries every child the wire shows, so no query runs here.
 *
 * Every amount goes out through [toExactDecimalString], never `.toDouble()` and never the scale-2
 * [org.example.project.utils.formatter.toDecimalString]: these columns are `DECIMAL(19,4)` and
 * pinning scale 2 on the wire would discard sub-cent precision the database holds — the defect the
 * `:platform-money` rules exist to prevent. The client parses to a `Decimal` and formats for display.
 */
fun SalesInvoiceAggregate.toDto(): SalesInvoiceDto.ResponseDto =
    SalesInvoiceDto.ResponseDto(
        id = header.id,
        invoiceNumber = header.invoiceNumber,
        status = header.status.name,
        revenueOrigin = header.revenueOrigin.name,
        invoiceTypeCode = header.invoiceTypeCode,
        precedingInvoiceId = header.precedingSalesInvoiceId,
        billId = header.billId,
        debtorId = header.debtorId,
        buyerName = header.buyer.name,
        buyerVatId = header.buyer.vatId,
        buyerStreet = header.buyer.street,
        buyerZip = header.buyer.zip,
        buyerCity = header.buyer.city,
        buyerCountry = header.buyer.country,
        buyerEmail = header.buyer.email,
        sellerName = header.seller.name,
        sellerVatId = header.seller.vatId,
        sellerTaxNumber = header.seller.taxNumber,
        issueDate = header.issueDate.toString(),
        serviceDate = header.serviceDate.toString(),
        dueDate = header.dueDate?.toString(),
        currency = header.currency,
        lineNetTotal = header.totals.lineNetTotal?.toExactDecimalString(),
        taxTotal = header.totals.taxTotal?.toExactDecimalString(),
        taxInclusiveTotal = header.totals.taxInclusiveTotal?.toExactDecimalString(),
        prepaidAmount = header.totals.prepaidAmount?.toExactDecimalString(),
        amountDue = header.totals.amountDue?.toExactDecimalString(),
        openAmount = header.totals.openAmount?.toExactDecimalString(),
        notes = header.notes,
        paymentTermsText = header.paymentTermsText,
        // The booking row is the decisions layer: the editor reads the revenue account and BU back
        // from here, not from the debtor — master data is editable, what 4d will post is not.
        revenueAccountNo = booking?.revenueAccountNo,
        buCode = booking?.buCode,
        documentId = header.documentId,
        issuedAt = header.issuedAt?.toString(),
        cancelledAt = header.cancelledAt?.toString(),
        lines =
            lines.sortedBy { it.lineNo }.map {
                SalesInvoiceDto.LineDto(
                    lineNo = it.lineNo,
                    itemName = it.itemName,
                    itemDescription = it.itemDescription,
                    quantity = it.quantity.toExactDecimalString(),
                    grossUnitPrice = it.grossUnitPrice.toExactDecimalString(),
                    netUnitPrice = it.netUnitPrice.toExactDecimalString(),
                    netAmount = it.lineNetAmount.toExactDecimalString(),
                    vatAmount = it.vatAmount.toExactDecimalString(),
                    grossAmount = it.lineGrossAmount.toExactDecimalString(),
                    vatRate = it.vatRate.toExactDecimalString(),
                )
            },
        vatBreakdown =
            vatBreakdown.map {
                SalesInvoiceDto.VatRowDto(
                    vatRate = it.vatRate.toExactDecimalString(),
                    vatCategoryCode = it.vatCategoryCode,
                    taxableAmount = it.taxableAmount.toExactDecimalString(),
                    vatAmount = it.vatAmount.toExactDecimalString(),
                )
            },
        taxExclusiveTotal = header.totals.taxExclusiveTotal?.toExactDecimalString(),
        allowanceTotal = header.totals.allowanceTotal?.toExactDecimalString(),
        allowances =
            allowances.sortedBy { it.position }.map {
                SalesInvoiceDto.AllowanceChargeDto(
                    position = it.position,
                    isCharge = it.isCharge,
                    amount = it.amount.toExactDecimalString(),
                    vatAmount = it.vatAmount.toExactDecimalString(),
                    grossAmount = it.grossAmount.toExactDecimalString(),
                    vatCategoryCode = it.vatCategoryCode,
                    vatRate = it.vatRate.toExactDecimalString(),
                    reason = it.reasonText,
                    reasonCode = it.reasonCode,
                )
            },
    )

/** The list projection: no lines, no VAT rows — the list never shows them and they cost a query each. */
fun SalesInvoiceRecord.toListItemDto(): SalesInvoiceDto.ListItemDto =
    SalesInvoiceDto.ListItemDto(
        id = id,
        invoiceNumber = invoiceNumber,
        status = status.name,
        invoiceTypeCode = invoiceTypeCode,
        issueDate = issueDate.toString(),
        buyerName = buyer.name,
        currency = currency,
        taxInclusiveTotal = totals.taxInclusiveTotal?.toExactDecimalString(),
        openAmount = totals.openAmount?.toExactDecimalString(),
        hasDocument = documentId != null,
    )
