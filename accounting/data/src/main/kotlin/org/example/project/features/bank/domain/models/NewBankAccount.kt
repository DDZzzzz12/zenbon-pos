package org.example.project.features.bank.domain.models

/** A bank account to create. Raw values: the repository canonicalises the IBAN and turns blank optionals into null. */
data class NewBankAccount(
    val shopId: Long,
    val iban: String,
    val bic: String?,
    val bankName: String?,
    val accountHolder: String?,
    val ledgerAccount: String?,
    val currency: String = "EUR",
)
