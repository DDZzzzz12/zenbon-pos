package org.example.project.features.salesinvoice.einvoice

import org.example.project.core.utils.CountryCodeNormalizer
import org.example.project.einvoice.check.EInvoiceInvariants
import org.example.project.einvoice.check.En16931AmountRules
import org.example.project.einvoice.check.En16931RequiredFields
import org.example.project.einvoice.model.EInvoice
import org.example.project.einvoice.syntax.CiiInvoiceWriter
import org.example.project.features.salesinvoice.domain.models.SalesInvoiceAggregate

/**
 * The EN 16931 checks a ZUGFeRD issue runs **before** the §14 number is consumed, and the CII it embeds after. Pure:
 * no database, no config, no PDF.
 */
object SalesInvoiceEInvoiceRules {
    /**
     * Maps [aggregate] to the syntax-neutral model and runs the structural, required-field, country-code and amount
     * checks; null when it is a valid EN 16931 document, else the first problem (e.g. a missing buyer address).
     *
     * A DRAFT carries no invoice number yet — the issue assigns one right after this passes — so BT-1 is validated
     * with a placeholder standing in for the number-to-be. Every other field is the real value off the invoice.
     */
    fun validate(aggregate: SalesInvoiceAggregate): String? {
        val mapped = SalesInvoiceToEInvoice.map(aggregate)
        val einvoice = if (mapped.invoiceNumber.isBlank()) mapped.copy(invoiceNumber = "PENDING-ISSUE") else mapped
        return EInvoiceInvariants.check(einvoice)
            ?: En16931RequiredFields.check(einvoice)
            ?: unassignedCountry(einvoice)
            ?: En16931AmountRules.check(einvoice)
    }

    /** The EN 16931 CII of an issued [aggregate], embedded verbatim in its ZUGFeRD PDF/A-3. */
    fun ciiXml(aggregate: SalesInvoiceAggregate): ByteArray = CiiInvoiceWriter.write(SalesInvoiceToEInvoice.map(aggregate))

    /**
     * [En16931RequiredFields] checks the code's shape; this checks it is an assigned code, so a two-letter typo such
     * as `DX` is refused before the number is consumed instead of shipped.
     */
    private fun unassignedCountry(einvoice: EInvoice): String? {
        val parties = listOfNotNull("seller country (BT-40)" to einvoice.seller, einvoice.buyer?.let { "buyer country (BT-55)" to it })
        val (term, party) = parties.firstOrNull { (_, party) -> CountryCodeNormalizer.toIso2(party.country) == null } ?: return null
        return "$term '${party.country}' is not a recognised ISO 3166-1 alpha-2 country code"
    }
}
