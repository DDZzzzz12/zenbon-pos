package org.example.project.features.partner

import org.example.project.testutils.seed.accounting.AccountingScopeTest
import org.example.project.testutils.seed.accounting.changed
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** The party record: identity that both accounting roles point at. */
@Tag("testdb")
@DisplayName("Business partner table")
class BusinessPartnerTableTest : AccountingScopeTest() {
    @Test
    fun `a party stores identity and starts unmerged`() {
        val id =
            tx {
                fx.partners
                    .insert {
                        this.shopId = seededShopId
                        name = "Metro AG"
                        normalizedName = "metro"
                        vatId = "DE123456789"
                        city = "Berlin"
                    }.id
            }

        tx {
            val party = fx.partners.findById(id)!!
            assertEquals("Metro AG", party.name)
            assertEquals("DE123456789", party.vatId)
            assertEquals("Berlin", party.city)
            assertNull(party.mergedInto, "a new party is not merged into anything")
        }
    }

    @Test
    fun `normalized_name defaults to empty string and active defaults to true`() {
        val id =
            tx {
                fx.partners
                    .insert {
                        this.shopId = seededShopId
                        name = "Kein Normalname GmbH"
                    }.id
            }

        tx {
            val party = fx.partners.findById(id)!!
            assertEquals("", party.normalizedName)
            assertTrue(party.isActive)
        }
    }

    @Test
    fun `mergedInto round-trips through a reload in a separate transaction`() {
        val (aId, bId) =
            tx {
                val a =
                    fx.partners.insert {
                        this.shopId = seededShopId
                        name = "Metro AG"
                    }
                val b =
                    fx.partners.insert {
                        this.shopId = seededShopId
                        name = "Metro GmbH (Duplikat)"
                    }
                b.changed { mergedIntoPartnerId = a.id }
                a.id to b.id
            }

        tx {
            val b = fx.partners.findById(bId)!!
            assertEquals(aId, b.mergedInto?.id)
        }
    }
}
