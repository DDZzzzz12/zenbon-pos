package org.example.project.routes

import io.ktor.client.request.bearerAuth
import io.ktor.client.request.get
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpStatusCode
import kotlinx.coroutines.runBlocking
import org.example.project.core.domain.dto.product.ProductDto
import org.example.project.features.product.domain.service.ProductService
import org.example.project.testutils.TestAuthHelper
import org.example.project.testutils.seed.createProduct
import org.example.project.testutils.seed.testDbApp
import org.example.project.testutils.testJson
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import org.koin.core.context.GlobalContext
import kotlin.test.assertEquals

/**
 * `.sortedBy { it.categoryId }` ran AFTER the repository applied LIMIT/OFFSET, so each page was
 * sorted only inside itself while the page boundary came from an unordered scan. Two pages of a
 * category-interleaved product set therefore read A,B,A,B instead of A,A,B,B — and the boundary
 * was not stable, so a row could be duplicated or skipped between page queries.
 *
 * These cases pin the paging and tier behaviour end to end. The row order alone cannot prove the
 * ORDER BY is in the SQL (the planner may answer from idx_product_category_active in index order); that proof
 * lives in `ProductRepositoryContract` (`:ecr-server`), which inserts out of order and moves heap
 * tuples on SQLite and PostgreSQL. The product reads run through the SQLDelight repository, whose
 * statements QueryCounter does not capture, so the SQL-capture assertion went away.
 */
@Tag("testdb")
@DisplayName("Product list ordering is produced by SQL")
class ProductListOrderingTest {
    @Test
    fun `paging through the product list yields one globally category-ordered sequence`() =
        testDbApp(
            setupData = { db ->
                db.seed.admin()
                val catA = db.seed.category("Cat A")
                val catB = db.seed.category("Cat B")
                // Interleaved insertion order on purpose: A, B, A, B.
                db.seed.createProduct(catA.id, "Ord 1", "ORD_1")
                db.seed.createProduct(catB.id, "Ord 2", "ORD_2")
                db.seed.createProduct(catA.id, "Ord 3", "ORD_3")
                db.seed.createProduct(catB.id, "Ord 4", "ORD_4")
            },
        ) { client, db ->
            val token = TestAuthHelper.loginAsAdmin(client)

            suspend fun page(offset: Int): List<ProductDto.ProductResponseDto> {
                val response = client.get("/api/products?limit=2&offset=$offset") { bearerAuth(token) }
                assertEquals(HttpStatusCode.OK, response.status)
                return testJson.decodeFromString<List<ProductDto.ProductResponseDto>>(response.bodyAsText())
            }

            val paged = page(0) + page(2)

            assertEquals(4, paged.size, "the two pages must together cover all four products")
            assertEquals(
                setOf("ORD_1", "ORD_2", "ORD_3", "ORD_4"),
                paged.map { it.productNumber }.toSet(),
                "paging must neither skip nor duplicate a product; got ${paged.map { it.productNumber }}",
            )
            assertEquals(
                paged.map { it.categoryId }.sorted(),
                paged.map { it.categoryId },
                "categoryId must be ordered by SQL across the whole result set, not inside each page; " +
                    "got ${paged.map { "${it.productNumber}:${it.categoryId}" }}",
            )
            assertEquals(
                listOf("ORD_1", "ORD_3", "ORD_2", "ORD_4"),
                paged.map { it.productNumber },
                "with ORDER BY category_id, id the interleaved set must come back grouped by category " +
                    "and id-ascending inside each category",
            )
        }

    @Test
    fun `paging one category yields one id-ordered sequence`() {
        var categoryId = 0
        testDbApp(
            setupData = { db ->
                db.seed.admin()
                val cat = db.seed.category("Cat Page")
                categoryId = cat.id
                (1..4).forEach { db.seed.createProduct(cat.id, "Cat $it", "CATP_$it") }
            },
        ) { client, db ->
            TestAuthHelper.loginAsAdmin(client)
            val service = GlobalContext.get().get<ProductService>()

            val page1 = runBlocking { service.getProductsByCategory(categoryId, limit = 2, offset = 0) }
            val page2 = runBlocking { service.getProductsByCategory(categoryId, limit = 2, offset = 2) }

            assertEquals(
                listOf("CATP_1", "CATP_2", "CATP_3", "CATP_4"),
                (page1 + page2).map { it.productNumber },
                "paging one category must neither skip nor duplicate a product",
            )
        }
    }

    /**
     * `offset` was applied as `results.drop(offset)` AFTER the fetch had already been capped at
     * `limit`, so page 2 of a 4-row match set was always empty: 4 number matches -> take(2) ->
     * drop(2) -> nothing. The fetch window has to cover `offset + limit` for the drop to have
     * anything left to hand back.
     */
    @Test
    fun `paging a search past the first page still returns the later matches`() =
        testDbApp(
            setupData = { db ->
                db.seed.admin()
                val cat = db.seed.category("Search")
                // Numbers match the term; names deliberately do not, keeping the two tiers disjoint.
                (1..4).forEach { db.seed.createProduct(cat.id, "Item $it", "SRCH_$it") }
            },
        ) { client, db ->
            TestAuthHelper.loginAsAdmin(client)
            val service = GlobalContext.get().get<ProductService>()

            val page1 = runBlocking { service.searchProductsByName("SRCH", limit = 2, offset = 0, includeInactive = false) }
            val page2 =
                runBlocking {
                    service.searchProductsByName("SRCH", limit = 2, offset = 2, includeInactive = false)
                }

            assertEquals(listOf("SRCH_1", "SRCH_2"), page1.map { it.productNumber }, "first page")
            assertEquals(
                listOf("SRCH_3", "SRCH_4"),
                page2.map { it.productNumber },
                "the second page must hold the remaining matches, not be empty",
            )
        }

    @Test
    fun `a search orders both its number tier and its name tier in SQL`() =
        testDbApp(
            setupData = { db ->
                db.seed.admin()
                val cat = db.seed.category("Tier")
                // Tier 1 — matched on productNumber.
                db.seed.createProduct(cat.id, "Numbered One", "TIERNUM_1")
                db.seed.createProduct(cat.id, "Numbered Two", "TIERNUM_2")
                // Tier 2 — matched on name only, so the second SELECT is exercised too.
                db.seed.createProduct(cat.id, "Tier Alpha", "ZZ_1")
                db.seed.createProduct(cat.id, "Tier Beta", "ZZ_2")
            },
        ) { client, db ->
            TestAuthHelper.loginAsAdmin(client)
            val service = GlobalContext.get().get<ProductService>()

            val found = runBlocking { service.searchProductsByName("TIER", limit = 10, offset = 0, includeInactive = false) }

            assertEquals(
                listOf("TIERNUM_1", "TIERNUM_2", "ZZ_1", "ZZ_2"),
                found.map { it.productNumber },
                "number matches come first, and each tier is id-ordered",
            )
        }
}
