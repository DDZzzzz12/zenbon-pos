package org.example.project.features.document.domain.mapper

import org.example.project.core.domain.dto.document.DocumentDto
import org.example.project.core.domain.dto.document.DocumentDto.LineItemDto
import org.example.project.core.domain.dto.document.DocumentDto.TaxLineItemDto
import org.example.project.features.document.domain.models.InvoiceAllowanceChargeRecord
import org.example.project.features.document.domain.models.InvoiceBookingRecord
import org.example.project.features.document.domain.models.InvoiceLineRecord
import org.example.project.features.document.domain.models.InvoiceRecord
import org.example.project.features.document.domain.models.InvoiceVatBreakdownRecord
import org.example.project.utils.formatter.toDecimalString
import org.example.project.utils.formatter.toExactDecimalString

/*
 * The invoice mappers on records. They run no query: everything comes from an [InvoiceAggregate] that
 * `InvoiceAggregateLoader` read for the whole batch.
 *
 * Money formatting rule, as for the rest of the normalized model:
 * - header totals and the booking `costAmount` are read as money and render at scale 2 via [toDecimalString];
 * - line values, VAT breakdown amounts and allowance amounts render at their stored scale via
 *   [toExactDecimalString], so a four-decimal BT-146 unit price is not silently rounded.
 * Rates (`vatRate`, `percentage`) are not money; they render exactly, preserving the stored DECIMAL(5,2).
 */

/** Converts an [InvoiceAggregate] to its DTO, including lines, VAT breakdown, allowances, booking and Storno. */
fun InvoiceAggregate.toDto(): DocumentDto.InvoiceDto {
    val header = invoice.header
    return DocumentDto.InvoiceDto(
        id = invoice.id,
        sourceDocumentId = invoice.sourceDocumentId,
        eInvoiceFormat = header.eInvoiceFormat,
        extractionSource = header.extractionSource,
        invoiceNumber = header.invoiceNumber,
        issueDate = header.issueDate?.toString(),
        dueDate = header.dueDate?.toString(),
        deliveryDate = header.deliveryDate?.toString(),
        currency = header.currency,
        invoiceTypeCode = header.invoiceTypeCode,
        precedingInvoiceReference = header.precedingInvoiceReference,
        buyerReference = header.buyerReference,
        sellerName = header.sellerName,
        sellerVatId = header.sellerVatId,
        sellerTaxNumber = header.sellerTaxNumber,
        sellerStreet = header.sellerStreet,
        sellerZip = header.sellerZip,
        sellerCity = header.sellerCity,
        sellerCountry = header.sellerCountry,
        sellerPhone = header.sellerPhone,
        sellerEmail = header.sellerEmail,
        paymentIban = header.paymentIban,
        paymentReference = header.paymentReference,
        paymentTermsText = header.paymentTermsText,
        lineNetTotal = header.lineNetTotal?.toDecimalString(),
        taxExclusiveTotal = header.taxExclusiveTotal?.toDecimalString(),
        taxTotal = header.taxTotal?.toDecimalString(),
        taxInclusiveTotal = header.taxInclusiveTotal?.toDecimalString(),
        amountDue = header.amountDue?.toDecimalString(),
        lines = lines.map { it.toDto() },
        vatBreakdown = vatBreakdown.map { it.toDto() },
        allowancesCharges = allowancesCharges.map { it.toDto() },
        booking = booking?.toDto(),
        storno = storno?.toDto(),
    )
}

/**
 * Normalized invoice → the legacy-shaped [DocumentDto.InvoiceMetadataDto] the detail endpoints and both
 * clients still consume.
 *
 * The exact inverse of `LegacyInvoiceSync`'s header, booking and VAT-row mapping, which is what made the
 * two models interchangeable in the first place. Three deliberate nulls:
 * - `invoiceType` — the normalized counterpart is BT-3 `invoiceTypeCode` (UNTDID 1001). Putting `"381"`
 *   under the panel's "Rechnungsart" would show an operator a code where they expect "Gutschrift", and
 *   mapping the code to German here would hardcode one language in a DTO and duplicate `adminApp`'s
 *   `InvoiceTypeCode`/`invoiceTypeCodeLabelKey`, which already does it in all three. The code is exposed
 *   correctly on `InvoiceDto.invoiceTypeCode`.
 * - a line's `grossAmount`, `netProductPrice`, `grossProductPrice`, `deliveryNoteId`, `taxExemptionReason`,
 *   `accountingInfo` — EN 16931 BG-25 records a net line amount and a rate, not a gross. Deriving one here
 *   would invent a value the supplier never asserted.
 * - `taxRate` when the invoice has more than one VAT breakdown row — the legacy header rate was nulled for
 *   exactly those invoices too, because a single header rate cannot represent a mixed 7 %/19 % bill.
 *   `taxLineItems` carries the per-rate split.
 */
fun InvoiceAggregate.toMetadataDto(): DocumentDto.InvoiceMetadataDto {
    val header = invoice.header
    val bookkeeping = booking

    return DocumentDto.InvoiceMetadataDto(
        vendorName = header.sellerName,
        invoiceNumber = header.invoiceNumber,
        invoiceDate = header.issueDate?.toString(),
        dueDate = header.dueDate?.toString(),
        netAmount = header.taxExclusiveTotal?.toDecimalString(),
        grossAmount = header.taxInclusiveTotal?.toDecimalString(),
        taxAmount = header.taxTotal?.toDecimalString(),
        taxRate = vatBreakdown.singleOrNull()?.vatRate?.toExactDecimalString(),
        currency = header.currency,
        iban = header.paymentIban,
        paymentReference = header.paymentReference,
        supplierCity = header.sellerCity,
        vatId = header.sellerVatId,
        accountNo = bookkeeping?.accountNo,
        bpAccountNo = bookkeeping?.bpAccountNo,
        deliveryDate = header.deliveryDate?.toString(),
        bookingText = bookkeeping?.bookingText,
        taxLineItems = vatBreakdown.map { it.toTaxLineItemDto() },
        lineItems = lines.map { it.toLegacyLineItemDto() },
        invoiceType = null,
        draweeNo = header.precedingInvoiceReference,
        supplierStreet = header.sellerStreet,
        supplierZip = header.sellerZip,
        supplierCountry = header.sellerCountry,
        supplierPhone = header.sellerPhone,
        supplierEmail = header.sellerEmail,
        paymentConditionsText = header.paymentTermsText,
        paidAt = bookkeeping?.paidAt?.toString(),
        paymentDunningBlock = bookkeeping?.paymentDunningBlock,
        costCategoryId = bookkeeping?.costCategoryId,
        costCategoryId2 = bookkeeping?.costCategoryId2,
        costAmount = bookkeeping?.costAmount?.toDecimalString(),
        buCode = bookkeeping?.buCode,
        typeOfReceivable = bookkeeping?.typeOfReceivable,
    )
}

/** Normalized invoice → the six document-list columns. `taxInclusiveTotal` is the gross the list shows. */
internal fun InvoiceRecord.toListColumns(): InvoiceListColumns =
    InvoiceListColumns(
        amount = header.taxInclusiveTotal?.toDecimalString(),
        date = header.issueDate?.toString(),
        reference = header.invoiceNumber,
        vendorName = header.sellerName,
        iban = header.paymentIban,
        currency = header.currency,
    )

/**
 * BG-23 row → the legacy tax line the panel renders.
 *
 * `grossAmount` is `taxable + vat` **by addition**, the exact inverse of `LegacyInvoiceSync.splitGross`,
 * which derived the pair from the gross by subtraction so that `taxable + vat == gross` holds bit-for-bit.
 * Recomputing the gross from the rate instead would reintroduce the rounding error that invariant exists to
 * prevent.
 */
private fun InvoiceVatBreakdownRecord.toTaxLineItemDto(): TaxLineItemDto =
    TaxLineItemDto(
        description = description.orEmpty(),
        netAmount = taxableAmount.toExactDecimalString(),
        taxRate = vatRate.toExactDecimalString(),
        taxAmount = vatAmount.toExactDecimalString(),
        grossAmount = (taxableAmount + vatAmount).toExactDecimalString(),
    )

/**
 * BG-25 line → the legacy line item the panel renders. `quantity` is the one numeric that stays a `Double`:
 * it is a count, not money, and the DTO has declared it that way since before the normalized model.
 */
private fun InvoiceLineRecord.toLegacyLineItemDto(): LineItemDto =
    LineItemDto(
        position = lineId,
        description = itemName,
        quantity = quantity.toDouble(),
        unit = unitCode,
        unitPrice = netUnitPrice.toExactDecimalString(),
        netAmount = lineNetAmount.toExactDecimalString(),
        taxRate = vatRate.toExactDecimalString(),
        productId = sellerItemId,
    )

/** Converts an [InvoiceLineRecord] (EN 16931 BG-25) to its DTO. */
fun InvoiceLineRecord.toDto(): DocumentDto.InvoiceLineDto =
    DocumentDto.InvoiceLineDto(
        lineId = lineId,
        itemName = itemName,
        quantity = quantity.toExactDecimalString(),
        unitCode = unitCode,
        netUnitPrice = netUnitPrice.toExactDecimalString(),
        lineNetAmount = lineNetAmount.toExactDecimalString(),
        vatCategoryCode = vatCategoryCode,
        vatRate = vatRate.toExactDecimalString(),
        itemDescription = itemDescription,
        sellerItemId = sellerItemId,
        buyerItemId = buyerItemId,
        itemStandardId = itemStandardId,
    )

/** Converts an [InvoiceVatBreakdownRecord] (EN 16931 BG-23) to its DTO. */
fun InvoiceVatBreakdownRecord.toDto(): DocumentDto.VatBreakdownDto =
    DocumentDto.VatBreakdownDto(
        vatCategoryCode = vatCategoryCode,
        vatRate = vatRate.toExactDecimalString(),
        taxableAmount = taxableAmount.toExactDecimalString(),
        vatAmount = vatAmount.toExactDecimalString(),
        exemptionReasonCode = exemptionReasonCode,
        exemptionReasonText = exemptionReasonText,
        description = description,
    )

/** Converts an [InvoiceAllowanceChargeRecord] (EN 16931 BG-20/BG-21) to its DTO. */
fun InvoiceAllowanceChargeRecord.toDto(): DocumentDto.AllowanceChargeDto =
    DocumentDto.AllowanceChargeDto(
        isCharge = isCharge,
        amount = amount.toExactDecimalString(),
        vatCategoryCode = vatCategoryCode,
        vatRate = vatRate.toExactDecimalString(),
        baseAmount = baseAmount?.toExactDecimalString(),
        percentage = percentage?.toExactDecimalString(),
        reasonCode = reasonCode,
        reasonText = reasonText,
    )

/** Converts an [InvoiceBookingRecord] to its DTO. */
fun InvoiceBookingRecord.toDto(): DocumentDto.InvoiceBookingDto =
    DocumentDto.InvoiceBookingDto(
        accountNo = accountNo,
        bpAccountNo = bpAccountNo,
        buCode = buCode,
        bookingText = bookingText,
        costCategoryId = costCategoryId,
        costCategoryId2 = costCategoryId2,
        costAmount = costAmount?.toDecimalString(),
        typeOfReceivable = typeOfReceivable,
        paymentDunningBlock = paymentDunningBlock,
        paidAt = paidAt?.toString(),
    )

/** Converts an [InvoiceStornoPair] to its DTO. */
fun InvoiceStornoPair.toDto(): DocumentDto.InvoiceStornoDto =
    DocumentDto.InvoiceStornoDto(
        originalInvoiceId = originalId,
        correctionInvoiceId = correctionId,
        reason = reason,
        cancelledAt = cancelledAt.toString(),
    )
