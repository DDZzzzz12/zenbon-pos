package org.example.project.features.supplier.domain.models

/** A `supplier_bank_account` row: an IBAN known for a party (stored as given, not canonicalised). */
data class SupplierBankAccountRecord(
    val id: Long,
    val partnerId: Long,
    val iban: String,
    val bic: String?,
    val firstSeenOnInvoiceId: Long?,
    val verified: Boolean,
)
