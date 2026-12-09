package org.example.project.features.supplier

import org.example.project.features.supplier.domain.repository.SupplierRepository
import org.example.project.features.supplier.domain.repository.SupplierSort
import org.example.project.testutils.seed.accounting.AccountingScopeTest
import org.example.project.testutils.seed.accounting.createSupplier
import org.example.project.testutils.seed.accounting.withCreditorNo
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * The creditor list's server-side search and ordering.
 *
 * Both are server-side rather than client-side for the reason `SuppliersViewModel` already gives
 * for the provisional filter: the list is paged, so a client-side filter would silently hide every
 * match beyond the current page.
 */
@Tag("testdb")
class SupplierSearchTest : AccountingScopeTest() {
    private val repo by lazy { repository<SupplierRepository>() }

    @Test
    fun `search matches the name case-insensitively`() {
        tx {
            repo.createSupplier(name = "Getränke Müller GmbH", vatId = "DE111111111")
            repo.createSupplier(name = "Metro AG", vatId = "DE123456789")

            assertEquals(listOf("Getränke Müller GmbH"), repo.list(search = "müller").map { it.party.name })
        }
    }

    @Test
    fun `search matches the vat id and the creditor number`() {
        tx {
            val metro = repo.createSupplier(name = "Metro AG", vatId = "DE123456789")
            repo.withCreditorNo(metro, "70001")
            repo.createSupplier(name = "Getränke Müller GmbH", vatId = "DE111111111")

            assertEquals(listOf("Metro AG"), repo.list(search = "de1234").map { it.party.name })
            assertEquals(listOf("Metro AG"), repo.list(search = "70001").map { it.party.name })
        }
    }

    @Test
    fun `count honours the same search`() {
        tx {
            repo.createSupplier(name = "Metro AG", vatId = "DE123456789")
            repo.createSupplier(name = "Getränke Müller GmbH", vatId = "DE111111111")

            assertEquals(2, repo.count())
            assertEquals(1, repo.count(search = "metro"))
        }
    }

    /** A blank box must not empty the list — the trim-to-null is what stops that. */
    @Test
    fun `a blank search is not a filter`() {
        tx {
            repo.createSupplier(name = "Metro AG", vatId = "DE123456789")

            assertEquals(1, repo.list(search = "   ").size)
            assertEquals(1, repo.count(search = "   "))
        }
    }

    @Test
    fun `search composes with the provisional filter rather than replacing it`() {
        tx {
            repo.createSupplier(name = "Metro AG", vatId = "DE123456789", isProvisional = false)
            repo.createSupplier(name = "Metro Provisorisch", vatId = null, isProvisional = true)

            val hits = repo.list(provisionalOnly = true, search = "metro")
            assertEquals(listOf("Metro Provisorisch"), hits.map { it.party.name })
        }
    }

    @Test
    fun `sort orders by the named column in the named direction`() {
        tx {
            repo.createSupplier(name = "Metro AG", vatId = "DE123456789")
            repo.createSupplier(name = "Aldi Nord", vatId = "DE222222222")

            assertEquals(
                listOf("Aldi Nord", "Metro AG"),
                repo.list(sort = SupplierSort.NAME, ascending = true).map { it.party.name },
            )
            assertEquals(
                listOf("Metro AG", "Aldi Nord"),
                repo.list(sort = SupplierSort.NAME, ascending = false).map { it.party.name },
            )
        }
    }

    @Test
    fun `sort by creditor number is a different order than by name`() {
        tx {
            repo.withCreditorNo(repo.createSupplier(name = "Aldi Nord", vatId = "DE222222222"), "70009")
            repo.withCreditorNo(repo.createSupplier(name = "Metro AG", vatId = "DE123456789"), "70001")

            assertEquals(
                listOf("Metro AG", "Aldi Nord"),
                repo.list(sort = SupplierSort.CREDITOR_NO, ascending = true).map { it.party.name },
            )
        }
    }

    /** An unknown or absent `sort` parameter must not 400 — it falls back to the default order. */
    @Test
    fun `parse falls back to NAME`() {
        assertEquals(SupplierSort.NAME, SupplierSort.parse(null))
        assertEquals(SupplierSort.NAME, SupplierSort.parse("nonsense"))
        assertEquals(SupplierSort.VAT_ID, SupplierSort.parse("vat_id"))
        assertTrue(SupplierSort.entries.isNotEmpty())
    }
}
