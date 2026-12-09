package org.example.project.features.supplier

import org.example.project.testutils.seed.accounting.AccountingScopeTest
import org.example.project.testutils.seed.accounting.DbPartner
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import java.sql.SQLException
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

@Tag("testdb")
class SupplierTableTest : AccountingScopeTest() {
    @Test
    fun `a supplier persists with its known bank accounts`() {
        tx {
            val supplier =
                fx.suppliers.insert {
                    this.partnerId = party("Metro AG", vatId = "DE123456789").id
                    creditorNo = "70001"
                    isProvisional = false
                }
            fx.insertRow("supplier_bank_account", "partner_id" to supplier.partner.id, "iban" to "DE89370400440532013000", "verified" to true)

            val reloaded = fx.suppliers.findById(supplier.id)!!
            // Identity is read off the party: the creditor role has no name or VAT ID of its
            // own any more. The intent of the assertion is unchanged — the values written are
            // the values that come back — only their home has moved.
            assertEquals("Metro AG", reloaded.partner.name)
            assertEquals("DE123456789", reloaded.partner.vatId)
            assertEquals("70001", reloaded.creditorNo)
            assertFalse(reloaded.isProvisional)
            val accounts = fx.rowsOf("supplier_bank_account", "partner_id" to reloaded.partner.id)
            assertEquals(1, accounts.size)
            assertTrue(accounts.first()["verified"] as Boolean)
        }
    }

    /**
     * The uniqueness that replaced `supplier_vat_id_unique`: **one creditor role per company**.
     *
     * It is deliberately not a unique index on `business_partner.vat_id` — a creditor and a debtor
     * that share a VAT ID stay two parties until a human merges them, and a unique index there would
     * make that merge unreachable (see `PartnerPerRoleTest`). The `SUPPLIER_VAT_ID_TAKEN` 409 the
     * create dialog renders lives in `SupplierServiceImpl.requireVatIdFree` instead.
     *
     * The second half of the old test survives in a new home: any number of *provisional* creditors
     * may exist without a VAT ID, each on its own party, which is what the resolver relies on when a
     * scan carries only a name.
     */
    @Test
    fun `a company carries at most one creditor role, yet any number may have no VAT ID`() {
        tx {
            fx.suppliers.insert {
                this.partnerId = party("Bäckerei Nord").id
                isProvisional = true
            }
            fx.suppliers.insert {
                this.partnerId = party("Bäckerei Süd").id
                isProvisional = true
            }
        }
        tx {
            assertEquals(
                2,
                fx.suppliers
                    .all()
                    .toList()
                    .count { it.partner.vatId == null },
            )
        }

        val metro = tx { party("Metro AG", vatId = "DE111111111").id }
        tx { fx.suppliers.insert { this.partnerId = fx.partners.findById(metro)!!.id } }
        assertFailsWith<SQLException> {
            tx {
                fx.suppliers.insert { this.partnerId = fx.partners.findById(metro)!!.id }
            }
        }
    }

    @Test
    fun `is_provisional defaults to false and active defaults to true`() {
        tx {
            val supplier =
                fx.suppliers.insert {
                    this.partnerId = party("Getränke Müller GmbH").id
                }
            assertFalse(supplier.isProvisional)
            assertTrue(supplier.isActive)
        }
    }

    /**
     * The party a role row points at, and now the only place its identity lives. `partner_id` is
     * non-null, so no `fx.suppliers.insert` here can stand on its own.
     */
    private fun party(
        name: String,
        vatId: String? = null,
    ): DbPartner =
        fx.partners.insert {
            this.shopId = seededShopId
            this.name = name
            this.vatId = vatId
        }
}
