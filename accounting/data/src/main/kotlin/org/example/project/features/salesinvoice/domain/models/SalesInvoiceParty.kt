package org.example.project.features.salesinvoice.domain.models

/** The buyer block of a `sales_invoice` row (`buyer_*`); [name] is NOT NULL, the rest optional. */
data class SalesInvoiceParty(
    val name: String,
    val vatId: String? = null,
    val street: String? = null,
    val zip: String? = null,
    val city: String? = null,
    val country: String? = null,
    val email: String? = null,
)
