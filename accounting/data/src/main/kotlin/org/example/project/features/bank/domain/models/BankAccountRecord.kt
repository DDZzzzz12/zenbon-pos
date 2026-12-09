package org.example.project.features.bank.domain.models

import kotlinx.datetime.LocalDateTime

/** A `bank_account` row as plain data: what [org.example.project.features.bank.domain.repository.BankAccountRepository] returns. */
data class BankAccountRecord(
    val id: Long,
    val shopId: Long,
    val iban: String,
    val bic: String?,
    val bankName: String?,
    val accountHolder: String?,
    val ledgerAccount: String?,
    val currency: String,
    val isActive: Boolean,
    val createdAt: LocalDateTime,
    val updatedAt: LocalDateTime?,
)
