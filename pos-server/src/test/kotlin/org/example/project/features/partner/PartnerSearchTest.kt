package org.example.project.features.partner

import kotlinx.coroutines.runBlocking
import org.example.project.core.config.ShopConfigurationManager
import org.example.project.db.Transactor
import org.example.project.features.partner.domain.repository.BusinessPartnerRepository
import org.example.project.features.supplier.data.service.SupplierServiceImpl
import org.example.project.features.supplier.domain.repository.SupplierRepository
import org.example.project.features.supplier.domain.repository.SupplierSort
import org.example.project.testutils.seed.accounting.AccountingScopeTest
import org.example.project.testutils.seed.accounting.changed
import org.example.project.testutils.seed.accounting.createSupplier
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals

/**
 * Search and ordering reach the party through the join, and read the name the party carries **now**.
 *
 * The business-partner migration left `business_partner.name` as the only name there is, so "which column?" is no longer the
 * question. What is still worth proving is that the list query joins at all and re-reads the party
 * on every call: each creditor here is created under one name and its party renamed afterwards, so
 * a query that answered from the name supplied at creation — a cached row, a denormalised copy
 * reintroduced later — would miss the search term and return the ordering back to front.
 */
@Tag("testdb")
@DisplayName("Creditor search and sort read the party's current name")
class PartnerSearchTest : AccountingScopeTest() {
    private val repository by lazy { repository<SupplierRepository>() }
    private val service by lazy { SupplierServiceImpl(repository, repository<BusinessPartnerRepository>(), ShopConfigurationManager, repository<Transactor>()) }

    @Test
    fun `a term matches the party's current name, not the one it was created with`() {
        tx {
            val supplier = repository.createSupplier(name = "Alt GmbH", vatId = "DE100000001")
            fx.partners[supplier.partnerId].changed { name = "Frischemarkt GmbH" }
        }

        val found =
            runBlocking {
                service.list(
                    provisionalOnly = false,
                    search = "Frischemarkt",
                    sort = SupplierSort.NAME,
                    ascending = true,
                    limit = 200,
                    offset = 0,
                )
            }

        assertEquals(listOf("Frischemarkt GmbH"), found.items.map { it.name })
    }

    /** The ordering key moves with the search: it is the party's name that decides the sequence. */
    @Test
    fun `the name ordering follows the party's current name, not the insertion order`() {
        tx {
            // The creditors are inserted in A-then-B order and their parties renamed to sort
            // the other way round, so an ordering that fell back to insertion order — or to a
            // name captured at creation — would return them reversed.
            fx.partners[repository.createSupplier(name = "Alpha GmbH", vatId = "DE100000002").partnerId].changed { name = "Zeta GmbH" }
            fx.partners[repository.createSupplier(name = "Beta GmbH", vatId = "DE100000003").partnerId].changed { name = "Anton GmbH" }
        }

        val listed =
            runBlocking {
                service.list(
                    provisionalOnly = false,
                    search = null,
                    sort = SupplierSort.NAME,
                    ascending = true,
                    limit = 200,
                    offset = 0,
                )
            }

        assertEquals(listOf("Anton GmbH", "Zeta GmbH"), listed.items.map { it.name })
    }
}
