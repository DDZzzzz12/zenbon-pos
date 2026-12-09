package org.example.project.features.bank.domain.repository

import org.example.project.features.bank.domain.models.BankAccountRecord
import org.example.project.features.bank.domain.models.NewBankAccount

/**
 * Our own bank accounts: plain data access, never opens a transaction, so callers run it inside their
 * own. IBAN arguments may be in any spacing or case — implementations canonicalise before comparing,
 * because banks print groups of four and CAMT does not.
 */
interface BankAccountRepository {
    /**
     * Stores [account] and returns the stored row.
     *
     * @throws DuplicateBankAccountIbanException when the IBAN is already registered (an [IllegalStateException])
     */
    fun create(account: NewBankAccount): BankAccountRecord

    fun findById(id: Long): BankAccountRecord?

    /** Null when [iban] is null, blank, or matches nothing. Spacing and case are ignored. */
    fun findByIban(iban: String?): BankAccountRecord?

    /** Active accounts by bank name (a missing name last), then id. */
    fun listActive(): List<BankAccountRecord>

    fun countAll(): Long
}
