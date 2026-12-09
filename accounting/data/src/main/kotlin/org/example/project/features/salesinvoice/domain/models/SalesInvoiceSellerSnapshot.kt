package org.example.project.features.salesinvoice.domain.models

/**
 * The seller identity a `sales_invoice` row froze (`seller_*`), snapshotted from `shop_info` at creation because
 * `shop_info` is editable and an issued invoice is not. Every column is nullable.
 */
data class SalesInvoiceSellerSnapshot(
    val name: String? = null,
    val vatId: String? = null,
    val taxNumber: String? = null,
    val street: String? = null,
    val zip: String? = null,
    val city: String? = null,
    val country: String? = null,
)
