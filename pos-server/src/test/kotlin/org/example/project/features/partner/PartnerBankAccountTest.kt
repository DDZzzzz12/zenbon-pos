package org.example.project.features.partner

import org.example.project.features.supplier.domain.repository.SupplierRepository
import org.example.project.testutils.seed.accounting.AccountingScopeTest
import org.example.project.testutils.seed.accounting.createSupplier
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals

/**
 * An IBAN belongs to the company, not to one direction of trade.
 *
 * Registering it through the creditor role stores it on the party, which is what lets the debtor
 * side eventually see it — debtors have no IBAN of their own at all today.
 */
@Tag("testdb")
@DisplayName("Partner bank accounts")
class PartnerBankAccountTest : AccountingScopeTest() {
    private val suppliers by lazy { repository<SupplierRepository>() }

    @Test
    fun `an IBAN registered via the creditor role is held by the party`() {
        tx {
            val supplier = suppliers.createSupplier(name = "Metro AG", vatId = "DE123456789")
            suppliers.registerBankAccount(supplier.partnerId, "DE21500500009876543210", bic = null, invoiceId = null)

            assertEquals(
                listOf("DE21500500009876543210"),
                suppliers.bankAccountsFor(listOf(supplier.partnerId))[supplier.partnerId].orEmpty().map { it.iban },
            )
        }
    }
}
