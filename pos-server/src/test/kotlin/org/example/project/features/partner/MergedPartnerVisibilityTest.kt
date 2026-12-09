package org.example.project.features.partner

import org.example.project.db.DatabaseEngine
import org.example.project.features.partner.data.repository.BusinessPartnerRepositoryImpl
import org.example.project.features.supplier.domain.repository.SupplierRepository
import org.example.project.testutils.seed.accounting.AccountingScopeTest
import org.example.project.testutils.seed.accounting.changed
import org.example.project.testutils.seed.accounting.createSupplier
import org.example.project.utils.formatter.currentTimeStamp
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

/**
 * A merged-away party is invisible to lookups, but still addressable by id.
 *
 * Both halves matter. If the resolver could still find it, an incoming invoice would attach a
 * creditor role to a company the operator has already declared a duplicate. If a read by id
 * 404'd instead of following the pointer, every stored reference to it would break.
 */
@Tag("testdb")
@DisplayName("Merged partners")
class MergedPartnerVisibilityTest : AccountingScopeTest() {
    private val partners by lazy { BusinessPartnerRepositoryImpl(repository<DatabaseEngine>(), ::currentTimeStamp) }
    private val suppliers by lazy { repository<SupplierRepository>() }

    @Test
    fun `the resolver's party lookup skips a merged party`() {
        val survivorId =
            tx {
                val survivor = suppliers.createSupplier(name = "Metro AG", vatId = "DE123456789")
                val loser = suppliers.createSupplier(name = "Metro Cash Carry", vatId = "DE999000111")
                fx.partners[loser.partnerId].changed { mergedIntoPartnerId = (fx.partners[survivor.partnerId]).id }
                survivor.party.id
            }

        tx {
            assertNull(
                suppliers.findPartner(vatId = "DE999000111", taxNumber = null, name = null),
                "a merged party must not be resolvable",
            )
            assertEquals(
                survivorId,
                suppliers.findPartner(vatId = "DE123456789", taxNumber = null, name = null)?.id,
            )
        }
    }

    /** The tax-number rung is the one nothing else covers, and it is easy to leave behind. */
    @Test
    fun `the tax number rung also skips a merged party`() {
        tx {
            val survivor = suppliers.createSupplier(name = "Metro AG", vatId = "DE123456789")
            val loser = suppliers.createSupplier(name = "Metro Cash Carry", taxNumber = "12/345/67890")
            fx.partners[loser.partnerId].changed { mergedIntoPartnerId = (fx.partners[survivor.partnerId]).id }
        }

        tx {
            assertNull(
                suppliers.findPartner(vatId = null, taxNumber = "12/345/67890", name = null),
                "every rung must exclude merged parties, not just the first",
            )
        }
    }

    /** The name rung, likewise. */
    @Test
    fun `the name rung also skips a merged party`() {
        tx {
            val survivor = suppliers.createSupplier(name = "Metro AG", vatId = "DE123456789")
            val loser = suppliers.createSupplier(name = "Nordfisch GmbH")
            fx.partners[loser.partnerId].changed { mergedIntoPartnerId = (fx.partners[survivor.partnerId]).id }
        }

        tx {
            assertNull(
                suppliers.findPartner(vatId = null, taxNumber = null, name = "Nordfisch GmbH"),
                "every rung must exclude merged parties, not just the first",
            )
        }
    }

    @Test
    fun `a read addressed to a merged party returns the survivor`() {
        tx {
            val survivor = suppliers.createSupplier(name = "Metro AG", vatId = "DE123456789")
            val loser = suppliers.createSupplier(name = "Metro Cash Carry", vatId = "DE999000111")
            fx.partners[loser.partnerId].changed { mergedIntoPartnerId = (fx.partners[survivor.partnerId]).id }

            assertEquals(
                survivor.party.id,
                partners.findByIdFollowingMerges(loser.party.id)?.id,
                "the pointer is followed rather than returning an empty shell",
            )
        }
    }
}
