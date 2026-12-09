package org.example.project.testutils.seed.documents

import org.example.project.features.bank.domain.models.BankAccountRecord
import org.example.project.features.bank.domain.models.NewBankAccount
import org.example.project.features.bank.domain.repository.BankAccountRepository
import org.example.project.features.partner.domain.models.NewBusinessPartner
import org.example.project.features.supplier.domain.models.NewSupplier
import org.example.project.features.supplier.domain.models.SupplierRecord
import org.example.project.features.supplier.domain.repository.SupplierRepository
import org.example.project.testutils.seed.TestSeed

// Parties through the production repositories (step 5 S4f), each call one write transaction.

/**
 * A supplier with its party under the first shop (`SupplierRepository.create`), as the H2 fixture
 * `SupplierRepository.createSupplier` made it; the TestDb twin of that helper.
 */
fun TestSeed.supplier(
    name: String,
    vatId: String? = null,
    taxNumber: String? = null,
    city: String? = null,
    isProvisional: Boolean = false,
): SupplierRecord =
    write {
        val suppliers = repository<SupplierRepository>()
        suppliers.create(
            NewSupplier(
                party =
                    NewBusinessPartner(
                        shopId = checkNotNull(suppliers.firstShopId()) { "No shop configured" },
                        name = name,
                        vatId = vatId,
                        taxNumber = taxNumber,
                        city = city,
                    ),
                isProvisional = isProvisional,
            ),
        )
    }

/** An own bank account of [shopId] (`BankAccountRepository.create`). */
fun TestSeed.bankAccount(
    shopId: Long,
    iban: String,
    bankName: String? = null,
): BankAccountRecord =
    write {
        repository<BankAccountRepository>().create(
            NewBankAccount(shopId, iban, bic = null, bankName = bankName, accountHolder = null, ledgerAccount = null),
        )
    }
