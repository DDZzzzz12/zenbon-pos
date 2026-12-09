package org.example.project.features.bill

import kotlinx.datetime.LocalDate
import kotlinx.datetime.atTime
import org.example.project.features.bill.domain.models.BillSearchFilter
import org.example.project.features.bill.domain.repository.BillRepository
import org.example.project.testutils.seed.TestDbScope
import org.example.project.testutils.seed.sales.BillRow
import org.example.project.testutils.seed.sales.historicBill
import org.example.project.testutils.seed.sales.sessionOwner
import org.example.project.testutils.seed.testDbApp
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import java.math.BigDecimal
import kotlin.test.assertEquals

/**
 * The Z-Bon "Rechnungen" tab walks `/bills/search` page by page (`searchAllReceipts`). Ordered by
 * `endTime` alone, bills closed in the same second came back in an arbitrary order per query, so a
 * page boundary could skip one bill and repeat another. The id now breaks the tie, and offset/limit
 * run in SQL against that same total order. With an amount bound the rows are filtered and paged in Kotlin, after the
 * same order, so those pages are just as stable.
 */
@Tag("testdb")
@DisplayName("Bill search pages are stable when endTime ties")
class BillSearchStablePagingTest {
    private lateinit var db: TestDbScope
    private val repository: BillRepository get() = db.seed.repository()
    private val closedAt = LocalDate(2026, 10, 1).atTime(21, 0, 0)

    @Test
    fun `paging over identical endTimes returns every bill exactly once`() =
        testDbApp(
            setupData = { scope ->
                db = scope
                scope.seed.admin()
                val tws = scope.seed.tableWithSession("PAGE")
                val owner = scope.seed.sessionOwner(tws.sessionId)
                repeat(BILL_COUNT) { i ->
                    scope.seed.historicBill(BillRow(owner, tws.sessionId, "PAGE-$i", "10.0000", "10.0000", closedAt, closedAt))
                }
            },
        ) { _, _ ->
            db.seed.read {
                val all = repository.search(BillSearchFilter(includeDeleted = true)).map { it.id }
                assertEquals(BILL_COUNT, all.size)
                assertEquals(all.sortedDescending(), all, "ties on endTime are ordered by id, newest first")

                val paged =
                    (0 until BILL_COUNT step PAGE_SIZE).flatMap { offset ->
                        repository
                            .search(BillSearchFilter(includeDeleted = true, offset = offset.toLong(), limit = PAGE_SIZE))
                            .map { it.id }
                    }
                assertEquals(all, paged, "the pages concatenate to the unpaged result: no bill skipped or repeated")
                assertEquals(BILL_COUNT, paged.toSet().size)

                assertEquals(
                    emptyList(),
                    repository.search(BillSearchFilter(includeDeleted = true, offset = BILL_COUNT.toLong(), limit = PAGE_SIZE)),
                    "the page after the last bill is empty, which ends the client's walk",
                )
            }
        }

    @Test
    fun `paging an amount-bounded search over identical endTimes returns every match exactly once`() =
        testDbApp(
            setupData = { scope ->
                db = scope
                scope.seed.admin()
                val tws = scope.seed.tableWithSession("PAGE")
                val owner = scope.seed.sessionOwner(tws.sessionId)
                repeat(BILL_COUNT) { i ->
                    // 9.50, 10.00, 10.50, …: every third bill falls below the bound, 9.50 sorting above 10.00 as text.
                    val amount = (BigDecimal("9.5000") + BigDecimal("0.5000") * BigDecimal(i % 3)).toPlainString()
                    scope.seed.historicBill(BillRow(owner, tws.sessionId, "PAGE-$i", amount, amount, closedAt, closedAt))
                }
            },
        ) { _, _ ->
            db.seed.read {
                val bound = BigDecimal("10.00")
                val all = repository.search(BillSearchFilter(includeDeleted = true, minAmount = bound)).map { it.id }
                assertEquals(BILL_COUNT - (BILL_COUNT + 2) / 3, all.size, "the 9.50 bills are left out")
                assertEquals(all.sortedDescending(), all, "ties on endTime are ordered by id, newest first")

                val paged =
                    (0 until all.size step PAGE_SIZE).flatMap { offset ->
                        repository
                            .search(BillSearchFilter(includeDeleted = true, minAmount = bound, offset = offset.toLong(), limit = PAGE_SIZE))
                            .map { it.id }
                    }
                assertEquals(all, paged, "the in-memory pages concatenate to the unpaged result")
                assertEquals(
                    emptyList(),
                    repository.search(BillSearchFilter(includeDeleted = true, minAmount = bound, offset = all.size.toLong(), limit = PAGE_SIZE)),
                )
            }
        }

    private companion object {
        const val BILL_COUNT = 23
        const val PAGE_SIZE = 5
    }
}
