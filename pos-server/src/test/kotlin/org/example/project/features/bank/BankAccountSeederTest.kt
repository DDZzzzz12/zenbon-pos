package org.example.project.features.bank

import org.example.project.features.bank.data.service.BankAccountSeeder
import org.example.project.testutils.seed.accounting.AccountingScopeTest
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals

@Tag("testdb")
class BankAccountSeederTest : AccountingScopeTest() {
    private fun seeder() = BankAccountSeeder(repository(), repository())

    /** The shop's legacy inline bank columns, which only a historic shop row carries (no repository writes them). */
    private fun shopBank(
        iban: String?,
        name: String? = null,
        bic: String? = null,
    ) {
        seed.rows.update(
            "shop_info",
            set = mapOf("shop_bank_iban" to iban, "shop_bank_name" to name, "shop_bank_bic" to bic),
            where = mapOf("shop_id" to shopId),
        )
    }

    private fun accountCount(): Long = db.sql.long("SELECT COUNT(*) FROM bank_account")

    @Test
    fun `the shop's inline IBAN becomes the first account`() {
        shopBank("DE89 3704 0044 0532 0130 00", name = "Commerzbank", bic = "COBADEFFXXX")

        assertEquals(1, tx { seeder().run() })

        val account = db.sql.rows("SELECT iban, bank_name FROM bank_account ORDER BY id").first()
        assertEquals("DE89370400440532013000", account["iban"])
        assertEquals("Commerzbank", account["bank_name"])
    }

    @Test
    fun `running twice creates nothing new`() {
        shopBank("DE89370400440532013000")
        tx { seeder().run() }
        assertEquals(0, tx { seeder().run() })
        assertEquals(1L, accountCount())
    }

    @Test
    fun `a shop with no IBAN seeds nothing and is not an error`() {
        shopBank(null)
        assertEquals(0, tx { seeder().run() })
        assertEquals(0L, accountCount())
    }
}
