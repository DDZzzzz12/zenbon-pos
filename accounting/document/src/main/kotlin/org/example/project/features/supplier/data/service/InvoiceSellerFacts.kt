package org.example.project.features.supplier.data.service

/**
 * What [SupplierResolver] reads from an invoice: its id, the supplier it is already linked to, and the
 * seller it asserts (EN 16931 BT-27 ff.) with the IBAN it asks to be paid to.
 */
data class InvoiceSellerFacts(
    val invoiceId: Long,
    val linkedSupplierId: Long?,
    val sellerName: String?,
    val sellerVatId: String?,
    val sellerTaxNumber: String?,
    val sellerStreet: String?,
    val sellerZip: String?,
    val sellerCity: String?,
    val sellerCountry: String?,
    val sellerEmail: String?,
    val sellerPhone: String?,
    val paymentIban: String?,
)
