package org.example.project.features.supplier

import kotlinx.datetime.LocalDateTime
import org.example.project.features.supplier.domain.repository.SupplierRepository
import org.example.project.features.supplier.domain.repository.SupplierSort
import org.example.project.testutils.seed.accounting.AccountingScopeTest
import org.example.project.testutils.seed.accounting.createSupplier
import org.example.project.utils.formatter.currentTimeStamp
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import java.math.BigDecimal
import kotlin.test.assertEquals

private val YEAR_START = LocalDateTime(2026, 1, 1, 0, 0)

/**
 * The aggregate ordering, on the engine that actually ships (TestDb: embedded PostgreSQL on the fresh-install baseline).
 *
 * `SupplierAggregateSortTest` proves the same rules on H2, and that is not enough on its own here:
 * the thing under test is where SQL puts a NULL, and H2 and PostgreSQL choose differently when left
 * to themselves — PostgreSQL sorts NULLs *last* ascending, H2 sorts them *first*. A supplier we owe
 * nothing produces `SUM(...) = NULL`, so on the default ordering the two engines would disagree
 * about whether it heads or tails a list ordered by what is outstanding.
 *
 * The repository states the placement explicitly instead of relying on either default. This is the
 * test that shows the statement is what the engine obeys, rather than H2's default happening to
 * match what was wanted.
 */
@Tag("testdb")
@DisplayName("Supplier aggregate ordering — real PostgreSQL (zonky)")
class SupplierAggregateSortPostgresTest : AccountingScopeTest() {
    private val repo by lazy { repository<SupplierRepository>() }

    private fun seed() {
        tx {
            val owed = repo.createSupplier(name = "Wir schulden", vatId = null)
            fx.invoices.insert {
                this.supplierId = supplierEntity(owed).id
                invoiceNumber = "RE-1"
                openAmount = BigDecimal("250.00")
                createdAt = currentTimeStamp()
            }
            // No invoice at all, so its SUM is NULL rather than zero.
            repo.createSupplier(name = "Nichts offen", vatId = null)
        }
    }

    @Test
    fun `a supplier with nothing outstanding sorts as the smallest amount, not wherever NULL falls`() {
        seed()

        tx {
            assertEquals(
                listOf("Nichts offen", "Wir schulden"),
                repo.list(sort = SupplierSort.OPEN_TOTAL, ascending = true, ytdSince = YEAR_START).map { it.party.name },
                "ascending: nothing owed is the least owed",
            )
            assertEquals(
                listOf("Wir schulden", "Nichts offen"),
                repo.list(sort = SupplierSort.OPEN_TOTAL, ascending = false, ytdSince = YEAR_START).map { it.party.name },
                "descending: the largest debt heads the list",
            )
        }
    }

    /** Ordering by an aggregate must not drop the rows that have none of it. */
    @Test
    fun `both suppliers are returned whichever aggregate is ordered by`() {
        // The H2-era class shared one database across its tests (PER_CLASS) and this test read the rows the other one
        // seeded; on TestDb every test has its own database, so it seeds the same fixture itself.
        seed()

        tx {
            assertEquals(2, repo.list(sort = SupplierSort.OPEN_TOTAL, ytdSince = YEAR_START).size)
            assertEquals(2, repo.list(sort = SupplierSort.YTD_SPEND, ytdSince = YEAR_START).size)
        }
    }
}
