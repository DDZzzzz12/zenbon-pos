package org.example.project.features.salesinvoice.einvoice

import org.example.project.core.utils.CountryCodeNormalizer
import org.example.project.einvoice.model.EInvoice
import org.example.project.einvoice.model.EInvoiceAllowanceCharge
import org.example.project.einvoice.model.EInvoiceFormat
import org.example.project.einvoice.model.EInvoiceLine
import org.example.project.einvoice.model.EInvoiceParty
import org.example.project.einvoice.model.EInvoiceVatBreakdown
import org.example.project.features.salesinvoice.domain.models.SalesInvoiceAggregate
import org.example.project.features.salesinvoice.domain.models.SalesInvoiceAllowanceChargeRecord
import org.example.project.features.salesinvoice.domain.models.SalesInvoiceLineRecord
import org.example.project.features.salesinvoice.domain.models.SalesInvoiceRecord
import org.example.project.features.salesinvoice.domain.models.SalesInvoiceVatBreakdownRecord

/**
 * Maps an issued invoice ([SalesInvoiceAggregate]) onto the syntax-neutral [EInvoice] model that [org.example.project
 * .einvoice.syntax.CiiInvoiceWriter] serializes.
 *
 * Pure: no DB access, no config, no PDF rendering — every value is read straight off the records
 * the caller already loaded (mirrors [org.example.project.features.salesinvoice.domain.service
 * .SalesInvoicePdfData] / `SalesInvoiceServiceImpl.toPdfData()`, the PDF's equivalent read). The
 * seller block comes from the invoice's own `seller_*` snapshot columns, never live `shop_info` —
 * `sales_invoice` freezes them at issue time for exactly this reason (a shop that moves must not
 * rewrite an e-invoice issued two years ago). `shop_info` carries no seller-contact-email column, so
 * [EInvoiceParty.email] is left null on the seller side; the buyer side has its own `buyer_email`.
 *
 * The preceding invoice a 381 reverses is the aggregate's explicitly loaded [SalesInvoiceAggregate.preceding]; lines
 * and VAT rows are taken in the aggregate's (id) order, allowances by `position`.
 */
object SalesInvoiceToEInvoice {
    fun map(aggregate: SalesInvoiceAggregate): EInvoice = EInvoiceCentRounding.apply(mapStored(aggregate))

    /** The invoice's stored values, unrounded — [EInvoiceCentRounding] then brings them to BR-DEC form. */
    private fun mapStored(aggregate: SalesInvoiceAggregate): EInvoice {
        val invoice = aggregate.header
        val totals = invoice.totals
        return EInvoice(
            format = EInvoiceFormat.ZUGFERD,
            // Nullable on the column (a DRAFT has no number yet); the mapper is only meaningful for
            // an issued invoice, where the number is always set.
            invoiceNumber = invoice.invoiceNumber.orEmpty(),
            issueDate = invoice.issueDate.date,
            currency = invoice.currency,
            seller = invoice.toSellerParty(),
            buyer = invoice.toBuyerParty(),
            vatBreakdown = aggregate.vatBreakdown.map { it.toEInvoiceVatBreakdown() },
            lines = aggregate.lines.map { it.toEInvoiceLine() },
            // BG-20/21: a promotion the till took off, as a document-level allowance (net, BT-92).
            allowancesCharges = aggregate.allowances.sortedBy { it.position }.map { it.toEInvoiceAllowanceCharge() },
            dueDate = invoice.dueDate?.date,
            deliveryDate = invoice.serviceDate.date,
            paymentReference = invoice.paymentReference,
            paymentTermsText = invoice.paymentTermsText,
            // `380` commercial invoice, `381` credit note — carried verbatim, the column already
            // holds the UNTDID 1001 code the invoice was issued under.
            invoiceTypeCode = invoice.invoiceTypeCode,
            // Only meaningful for a 381/384; a 380 has no preceding invoice and this reads null.
            precedingInvoiceReference = aggregate.preceding?.invoiceNumber,
            lineNetTotal = totals.lineNetTotal,
            allowanceTotal = totals.allowanceTotal,
            chargeTotal = totals.chargeTotal,
            taxExclusiveTotal = totals.taxExclusiveTotal,
            taxTotal = totals.taxTotal,
            taxInclusiveTotal = totals.taxInclusiveTotal,
            amountDue = totals.amountDue,
            prepaidAmount = totals.prepaidAmount,
        )
    }

    private fun SalesInvoiceRecord.toSellerParty() =
        EInvoiceParty(
            name = seller.name.orEmpty(),
            vatId = seller.vatId,
            taxNumber = seller.taxNumber,
            street = seller.street,
            zip = seller.zip,
            city = seller.city,
            country = isoCountry(seller.country),
        )

    private fun SalesInvoiceRecord.toBuyerParty() =
        EInvoiceParty(
            name = buyer.name,
            vatId = buyer.vatId,
            street = buyer.street,
            zip = buyer.zip,
            city = buyer.city,
            country = isoCountry(buyer.country),
            email = buyer.email,
        )

    /**
     * BT-40/BT-55 must be an ISO 3166-1 alpha-2 code, while `shop_info.shop_country` is free text
     * ("Germany" by the setup wizard's default). A recognised name becomes its code; anything else is
     * carried verbatim so the pre-issue check can name it and refuse, rather than this mapper
     * guessing a country.
     */
    private fun isoCountry(raw: String?): String? = CountryCodeNormalizer.toIso2(raw) ?: raw?.trim()?.ifBlank { null }

    private fun SalesInvoiceLineRecord.toEInvoiceLine() =
        EInvoiceLine(
            lineId = lineNo.toString(),
            itemName = itemName,
            itemDescription = itemDescription,
            quantity = quantity,
            unitCode = unitCode,
            netUnitPrice = netUnitPrice,
            lineNetAmount = lineNetAmount,
            vatCategoryCode = vatCategoryCode,
            vatRate = vatRate,
        )

    private fun SalesInvoiceAllowanceChargeRecord.toEInvoiceAllowanceCharge() =
        EInvoiceAllowanceCharge(
            isCharge = isCharge,
            amount = amount,
            vatCategoryCode = vatCategoryCode,
            vatRate = vatRate,
            baseAmount = baseAmount,
            percentage = percentage,
            reasonCode = reasonCode,
            reasonText = reasonText,
        )

    private fun SalesInvoiceVatBreakdownRecord.toEInvoiceVatBreakdown() =
        EInvoiceVatBreakdown(
            categoryCode = vatCategoryCode,
            rate = vatRate,
            taxableAmount = taxableAmount,
            vatAmount = vatAmount,
            exemptionReasonText = exemptionReasonText,
        )
}
