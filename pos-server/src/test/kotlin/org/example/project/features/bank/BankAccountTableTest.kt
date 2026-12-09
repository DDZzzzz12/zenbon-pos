package org.example.project.features.bank

import org.example.project.features.bank.domain.repository.BankAccountRepository
import org.example.project.testutils.seed.accounting.AccountingScopeTest
import org.example.project.utils.formatter.currentTimeStamp
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import java.sql.SQLException
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

/** The `bank_account` table's own shape: rows written column by column, read back through the repository. */
@Tag("testdb")
class BankAccountTableTest : AccountingScopeTest() {
    private fun accountRow(
        iban: String,
        vararg extra: Pair<String, Any?>,
    ): Long = seed.rows.insert("bank_account", "shop_id" to shopId, "iban" to iban, "created_at" to currentTimeStamp(), *extra)

    @Test
    fun `an account persists against its shop`() {
        val id =
            accountRow(
                "DE89370400440532013000",
                "bic" to "COBADEFFXXX",
                "bank_name" to "Commerzbank",
                "account_holder" to "Zenbon GmbH",
                "ledger_account" to "1200",
            )

        val reloaded = checkNotNull(tx { repository<BankAccountRepository>().findById(id) })
        assertEquals("DE89370400440532013000", reloaded.iban)
        assertEquals("1200", reloaded.ledgerAccount)
        assertEquals("EUR", reloaded.currency)
        assertTrue(reloaded.isActive)
    }

    /** The two inserts are separate transactions, so the second one meets the committed first row on the index. */
    @Test
    fun `iban is unique`() {
        accountRow("DE89370400440532013000")
        assertFailsWith<SQLException> { accountRow("DE89370400440532013000") }
    }
}
