package org.example.project.features.debtor

import org.example.project.features.debtor.domain.repository.DebtorRepository
import org.example.project.testutils.seed.accounting.AccountingScopeTest
import org.example.project.testutils.seed.accounting.createDebtor
import org.example.project.testutils.seed.accounting.deactivate
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals

/**
 * The Debitoren list's server-side search.
 *
 * Server-side for the same reason the active filter is: the list is paged, so a filter applied to a
 * fetched page would silently hide every match beyond it.
 */
@Tag("testdb")
class DebtorSearchTest : AccountingScopeTest() {
    private val repo by lazy { repository<DebtorRepository>() }

    @Test
    fun `search matches the name case-insensitively`() {
        tx {
            repo.createDebtor(shopId, name = "Acme GmbH", city = "Berlin")
            repo.createDebtor(shopId, name = "Beta Catering AG", city = "Hamburg")

            assertEquals(listOf("Acme GmbH"), repo.list(search = "acme").map { it.party.name })
        }
    }

    @Test
    fun `search matches the city, the VAT id and the debtor number`() {
        tx {
            repo.createDebtor(shopId, name = "Acme GmbH", city = "Berlin", vatId = "DE900000001", debtorNo = "10001")
            repo.createDebtor(shopId, name = "Beta Catering AG", city = "Hamburg")

            assertEquals(listOf("Acme GmbH"), repo.list(search = "berlin").map { it.party.name })
            assertEquals(listOf("Acme GmbH"), repo.list(search = "DE9000").map { it.party.name })
            assertEquals(listOf("Acme GmbH"), repo.list(search = "10001").map { it.party.name })
        }
    }

    /** A blank box must widen the list back, not empty it. */
    @Test
    fun `a blank search is not a filter`() {
        tx {
            repo.createDebtor(shopId, name = "Acme GmbH")

            assertEquals(1, repo.list(search = "   ").size)
            assertEquals(1, repo.count(search = "   "))
        }
    }

    @Test
    fun `search composes with the active filter rather than replacing it`() {
        tx {
            repo.createDebtor(shopId, name = "Acme GmbH")
            repo.deactivate(repo.createDebtor(shopId, name = "Acme Alt GmbH"))

            val hits = repo.list(activeOnly = true, search = "acme")
            assertEquals(listOf("Acme GmbH"), hits.map { it.party.name })
        }
    }

    @Test
    fun `count honours the same search`() {
        tx {
            repo.createDebtor(shopId, name = "Acme GmbH")
            repo.createDebtor(shopId, name = "Beta Catering AG")

            assertEquals(2, repo.count())
            assertEquals(1, repo.count(search = "acme"))
        }
    }
}
