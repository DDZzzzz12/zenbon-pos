package org.example.project.testutils.seed.accounting

/** A `invoice` row, the TestDb twin of `testutils.TestInvoice` (step 5 S4i) — see [DbRow]. */
class DbInvoice : DbRow("invoice") {
    var sourceDocumentId by long("source_document_id")
    var eInvoiceFormat by text("e_invoice_format")
    var extractionSource by requiredText("extraction_source")
    var invoiceNumber by text("invoice_number")
    var issueDate by dateTime("issue_date")
    var dueDate by dateTime("due_date")
    var deliveryDate by dateTime("delivery_date")
    var currency by requiredText("currency")
    var invoiceTypeCode by requiredText("invoice_type_code")
    var precedingInvoiceReference by text("preceding_invoice_reference")
    var buyerReference by text("buyer_reference")
    var sellerName by text("seller_name")
    var sellerVatId by text("seller_vat_id")
    var sellerTaxNumber by text("seller_tax_number")
    var sellerStreet by text("seller_street")
    var sellerZip by text("seller_zip")
    var sellerCity by text("seller_city")
    var sellerCountry by text("seller_country")
    var sellerPhone by text("seller_phone")
    var sellerEmail by text("seller_email")
    var supplierId by long("supplier_id")
    var contractId by long("contract_id")
    var paymentIban by text("payment_iban")
    var paymentReference by text("payment_reference")
    var paymentTermsText by text("payment_terms_text")
    var lineNetTotal by decimal("line_net_total")
    var taxExclusiveTotal by decimal("tax_exclusive_total")
    var taxTotal by decimal("tax_total")
    var taxInclusiveTotal by decimal("tax_inclusive_total")
    var amountDue by decimal("amount_due")
    var openAmount by decimal("open_amount")
    var createdAt by requiredDateTime("created_at")
    var updatedAt by dateTime("updated_at")
    var reviewedAt by dateTime("reviewed_at")

    /** This invoice's booking row, read on access. */
    val booking: DbInvoiceBooking?
        get() = tables.bookings.find("invoice_id" to id).firstOrNull()
}
