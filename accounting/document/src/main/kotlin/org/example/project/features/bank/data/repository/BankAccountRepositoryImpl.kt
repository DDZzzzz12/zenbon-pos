package org.example.project.features.bank.data.repository

import kotlinx.datetime.LocalDateTime
import org.example.project.accounting.db.AccountingDatabases
import org.example.project.db.DatabaseEngine
import org.example.project.db.UniqueKey
import org.example.project.features.bank.domain.models.BankAccountRecord
import org.example.project.features.bank.domain.models.NewBankAccount
import org.example.project.features.bank.domain.repository.BankAccountRepository
import org.example.project.features.bank.domain.repository.DuplicateBankAccountIbanException

/** The unique index that makes IBAN → account resolution total. */
val BANK_ACCOUNT_IBAN_KEY = UniqueKey("bank_account", listOf("iban"), "bank_account_iban_unique")

/**
 * [BankAccountRepository] on any [DatabaseEngine] (SQLite or PostgreSQL). Never opens a transaction.
 * `created_at` is stamped from [clock] and the stored row is read back.
 */
class BankAccountRepositoryImpl(
    private val engine: DatabaseEngine,
    private val clock: () -> LocalDateTime,
) : BankAccountRepository {
    private val queries = AccountingDatabases.create(engine.driver).bankAccountQueries

    override fun create(account: NewBankAccount): BankAccountRecord {
        try {
            queries.insertAccount(
                shopId = account.shopId,
                iban = canonicalIban(account.iban),
                bic = account.bic.blankToNull(),
                bankName = account.bankName.blankToNull(),
                accountHolder = account.accountHolder.blankToNull(),
                ledgerAccount = account.ledgerAccount.blankToNull(),
                currency = account.currency,
                createdAt = clock(),
            )
        } catch (e: Exception) {
            if (engine.errors.violates(e, BANK_ACCOUNT_IBAN_KEY)) throw DuplicateBankAccountIbanException(e)
            throw e
        }
        return checkNotNull(findById(engine.sql.lastInsertId())) { "Inserted bank account not found" }
    }

    override fun findById(id: Long): BankAccountRecord? = queries.selectById(id, ::toRecord).executeAsOneOrNull()

    override fun findByIban(iban: String?): BankAccountRecord? {
        val key = iban?.let { canonicalIban(it) }?.takeIf { it.isNotBlank() } ?: return null
        return queries.selectByIban(key, ::toRecord).executeAsOneOrNull()
    }

    override fun listActive(): List<BankAccountRecord> = queries.selectActive(::toRecord).executeAsList()

    override fun countAll(): Long = queries.countAll().executeAsOne()

    private fun String?.blankToNull(): String? = this?.takeIf { it.isNotBlank() }

    @Suppress("LongParameterList")
    private fun toRecord(
        id: Long,
        shopId: Long,
        iban: String,
        bic: String?,
        bankName: String?,
        accountHolder: String?,
        ledgerAccount: String?,
        currency: String,
        isActive: Boolean,
        createdAt: LocalDateTime,
        updatedAt: LocalDateTime?,
    ) = BankAccountRecord(id, shopId, iban, bic, bankName, accountHolder, ledgerAccount, currency, isActive, createdAt, updatedAt)
}
