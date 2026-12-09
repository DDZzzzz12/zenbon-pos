package org.example.project.routes

import io.ktor.client.HttpClient
import io.ktor.client.request.bearerAuth
import io.ktor.client.request.delete
import io.ktor.client.request.get
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpStatusCode
import io.ktor.http.content.TextContent
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long
import org.example.project.testutils.TestAuthHelper
import org.example.project.testutils.seed.TestDbScope
import org.example.project.testutils.seed.choiceGroup
import org.example.project.testutils.seed.testDbApp
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** HTTP contract of `/api/product-choice-groups`: attach, list, per-product read, sync feed and the category bulk pair. */
@Tag("testdb")
class ProductChoiceGroupRoutesTest {
    private data class Catalog(
        val categoryId: Int,
        val productIds: List<Long>,
        val sizeGroup: Int,
        val sauceGroup: Int,
    )

    private fun seedCatalog(db: TestDbScope): Catalog {
        db.seed.admin()
        db.seed.cashier()
        db.seed.shop()
        db.seed.defaultVatRates()
        val category = db.seed.category("Pizza")
        val first = db.seed.product(category.id, name = "Margherita", productNumber = "P1")
        val second = db.seed.product(category.id, name = "Salami", productNumber = "P2")
        return Catalog(
            categoryId = category.id,
            productIds = listOf(first.id, second.id),
            sizeGroup = db.seed.choiceGroup("Größe"),
            sauceGroup = db.seed.choiceGroup("Soße"),
        )
    }

    private suspend fun HttpClient.postJson(
        path: String,
        token: String,
        json: String,
    ): HttpResponse =
        post(path) {
            bearerAuth(token)
            setBody(TextContent(json, ContentType.Application.Json))
        }

    private fun items(response: String) =
        Json
            .parseToJsonElement(response)
            .jsonObject
            .getValue("items")
            .jsonArray

    @Test
    fun `attach keeps the given order, and the product read returns the groups`() {
        lateinit var catalog: Catalog
        testDbApp(setupData = { db -> catalog = seedCatalog(db) }) { client, _ ->
            val token = TestAuthHelper.loginAsAdmin(client)
            val product = catalog.productIds.first()

            val attach =
                client.postJson(
                    "/api/product-choice-groups",
                    token,
                    """{"productId":$product,"groupIds":[${catalog.sauceGroup},${catalog.sizeGroup}]}""",
                )
            assertEquals(HttpStatusCode.OK, attach.status, attach.bodyAsText())
            val attached = items(attach.bodyAsText()).map { it.jsonObject }
            assertEquals(2, attached.size)
            val bySort = attached.sortedBy { it.getValue("sortPosition").jsonPrimitive.int }
            assertEquals(listOf(catalog.sauceGroup, catalog.sizeGroup), bySort.map { it.getValue("groupId").jsonPrimitive.int })

            val read = client.get("/api/product-choice-groups/product/$product") { bearerAuth(token) }
            assertEquals(HttpStatusCode.OK, read.status, read.bodyAsText())
            val body = Json.parseToJsonElement(read.bodyAsText()).jsonObject
            assertEquals(product, body.getValue("productId").jsonPrimitive.long)
            assertEquals(2, body.getValue("groups").jsonArray.size)

            val all = client.get("/api/product-choice-groups") { bearerAuth(token) }
            assertEquals(HttpStatusCode.OK, all.status)
            assertEquals(2, items(all.bodyAsText()).size)
        }
    }

    @Test
    fun `attach replaces the previous set, and an empty list detaches everything`() {
        lateinit var catalog: Catalog
        testDbApp(setupData = { db -> catalog = seedCatalog(db) }) { client, _ ->
            val token = TestAuthHelper.loginAsAdmin(client)
            val product = catalog.productIds.first()
            client.postJson("/api/product-choice-groups", token, """{"productId":$product,"groupIds":[${catalog.sizeGroup},${catalog.sauceGroup}]}""")

            val replaced = client.postJson("/api/product-choice-groups", token, """{"productId":$product,"groupIds":[${catalog.sauceGroup}]}""")
            assertEquals(HttpStatusCode.OK, replaced.status, replaced.bodyAsText())
            assertEquals(
                listOf(catalog.sauceGroup),
                items(replaced.bodyAsText()).map {
                    it.jsonObject
                        .getValue("groupId")
                        .jsonPrimitive.int
                },
            )

            val cleared = client.postJson("/api/product-choice-groups", token, """{"productId":$product,"groupIds":[]}""")
            assertEquals(HttpStatusCode.OK, cleared.status, cleared.bodyAsText())
            assertEquals(0, items(cleared.bodyAsText()).size)
        }
    }

    @Test
    fun `attach refuses duplicate group ids and a non-positive product id`() {
        lateinit var catalog: Catalog
        testDbApp(setupData = { db -> catalog = seedCatalog(db) }) { client, _ ->
            val token = TestAuthHelper.loginAsAdmin(client)
            val product = catalog.productIds.first()
            val duplicate =
                client.postJson("/api/product-choice-groups", token, """{"productId":$product,"groupIds":[${catalog.sizeGroup},${catalog.sizeGroup}]}""")
            assertEquals(HttpStatusCode.BadRequest, duplicate.status, duplicate.bodyAsText())
            val zero = client.postJson("/api/product-choice-groups", token, """{"productId":0,"groupIds":[${catalog.sizeGroup}]}""")
            assertEquals(HttpStatusCode.BadRequest, zero.status, zero.bodyAsText())

            val all = client.get("/api/product-choice-groups") { bearerAuth(token) }
            assertEquals(0, items(all.bodyAsText()).size, "a refused attach writes nothing")
        }
    }

    @Test
    fun `an unknown group or product is a 400, not a server error, and writes nothing`() {
        lateinit var catalog: Catalog
        testDbApp(setupData = { db -> catalog = seedCatalog(db) }) { client, _ ->
            val token = TestAuthHelper.loginAsAdmin(client)
            val product = catalog.productIds.first()
            val unknownGroup = client.postJson("/api/product-choice-groups", token, """{"productId":$product,"groupIds":[${catalog.sizeGroup},999999]}""")
            assertEquals(HttpStatusCode.BadRequest, unknownGroup.status, unknownGroup.bodyAsText())
            val unknownProduct = client.postJson("/api/product-choice-groups", token, """{"productId":999999,"groupIds":[${catalog.sizeGroup}]}""")
            assertEquals(HttpStatusCode.BadRequest, unknownProduct.status, unknownProduct.bodyAsText())
            val bulkUnknownGroup =
                client.postJson(
                    "/api/product-choice-groups/bulk-category",
                    token,
                    """{"categoryId":${catalog.categoryId},"groupIds":[${catalog.sizeGroup},999999]}""",
                )
            assertEquals(HttpStatusCode.BadRequest, bulkUnknownGroup.status, bulkUnknownGroup.bodyAsText())

            val all = client.get("/api/product-choice-groups") { bearerAuth(token) }
            assertEquals(0, items(all.bodyAsText()).size, "a refused attach writes nothing, not even the known group")
        }
    }

    @Test
    fun `the per-product read refuses a non-numeric id`() {
        lateinit var catalog: Catalog
        testDbApp(setupData = { db -> catalog = seedCatalog(db) }) { client, _ ->
            val token = TestAuthHelper.loginAsAdmin(client)
            val res = client.get("/api/product-choice-groups/product/abc") { bearerAuth(token) }
            assertEquals(HttpStatusCode.BadRequest, res.status)
        }
    }

    @Test
    fun `the sync feed returns links changed after the timestamp and refuses a malformed one`() {
        lateinit var catalog: Catalog
        testDbApp(setupData = { db -> catalog = seedCatalog(db) }) { client, _ ->
            val token = TestAuthHelper.loginAsAdmin(client)
            client.postJson("/api/product-choice-groups", token, """{"productId":${catalog.productIds.first()},"groupIds":[${catalog.sizeGroup}]}""")

            val since = client.get("/api/product-choice-groups/sync/2000-01-01T00:00:00") { bearerAuth(token) }
            assertEquals(HttpStatusCode.OK, since.status, since.bodyAsText())
            assertEquals(1, items(since.bodyAsText()).size)

            val future = client.get("/api/product-choice-groups/sync/2999-01-01T00:00:00") { bearerAuth(token) }
            assertEquals(HttpStatusCode.OK, future.status)
            assertEquals(0, items(future.bodyAsText()).size)

            val bad = client.get("/api/product-choice-groups/sync/yesterday") { bearerAuth(token) }
            assertEquals(HttpStatusCode.BadRequest, bad.status)
        }
    }

    @Test
    fun `bulk attach covers every product in the category, skips existing links, and bulk detach removes them`() {
        lateinit var catalog: Catalog
        testDbApp(setupData = { db -> catalog = seedCatalog(db) }) { client, _ ->
            val token = TestAuthHelper.loginAsAdmin(client)
            client.postJson("/api/product-choice-groups", token, """{"productId":${catalog.productIds.first()},"groupIds":[${catalog.sizeGroup}]}""")

            val bulk =
                client.postJson(
                    "/api/product-choice-groups/bulk-category",
                    token,
                    """{"categoryId":${catalog.categoryId},"groupIds":[${catalog.sizeGroup},${catalog.sauceGroup}]}""",
                )
            assertEquals(HttpStatusCode.OK, bulk.status, bulk.bodyAsText())
            val result = Json.parseToJsonElement(bulk.bodyAsText()).jsonObject
            assertEquals(2, result.getValue("totalProducts").jsonPrimitive.int)
            assertEquals(3, result.getValue("assigned").jsonPrimitive.int)
            assertEquals(1, result.getValue("skipped").jsonPrimitive.int)

            val detach = client.delete("/api/product-choice-groups/bulk-category/${catalog.categoryId}/${catalog.sizeGroup}") { bearerAuth(token) }
            assertEquals(HttpStatusCode.NoContent, detach.status)
            val left = items(client.get("/api/product-choice-groups") { bearerAuth(token) }.bodyAsText())
            assertEquals(2, left.size)
            assertTrue(
                left.all {
                    it.jsonObject
                        .getValue("groupId")
                        .jsonPrimitive.int == catalog.sauceGroup
                },
            )
        }
    }

    @Test
    fun `bulk attach validates its body and bulk detach its path`() {
        lateinit var catalog: Catalog
        testDbApp(setupData = { db -> catalog = seedCatalog(db) }) { client, _ ->
            val token = TestAuthHelper.loginAsAdmin(client)
            val zeroCategory = client.postJson("/api/product-choice-groups/bulk-category", token, """{"categoryId":0,"groupIds":[${catalog.sizeGroup}]}""")
            assertEquals(HttpStatusCode.BadRequest, zeroCategory.status, zeroCategory.bodyAsText())
            val negativeGroup =
                client.postJson("/api/product-choice-groups/bulk-category", token, """{"categoryId":${catalog.categoryId},"groupIds":[-1]}""")
            assertEquals(HttpStatusCode.BadRequest, negativeGroup.status, negativeGroup.bodyAsText())
            val badPath = client.delete("/api/product-choice-groups/bulk-category/x/${catalog.sizeGroup}") { bearerAuth(token) }
            assertEquals(HttpStatusCode.BadRequest, badPath.status)
        }
    }

    @Test
    fun `a cashier reads the links but cannot change them, and no token is 401`() {
        lateinit var catalog: Catalog
        testDbApp(setupData = { db -> catalog = seedCatalog(db) }) { client, _ ->
            val cashier = TestAuthHelper.loginAsCashier(client)
            assertEquals(HttpStatusCode.OK, client.get("/api/product-choice-groups") { bearerAuth(cashier) }.status)
            assertEquals(
                HttpStatusCode.OK,
                client.get("/api/product-choice-groups/product/${catalog.productIds.first()}") { bearerAuth(cashier) }.status,
            )

            val attach =
                client.postJson(
                    "/api/product-choice-groups",
                    cashier,
                    """{"productId":${catalog.productIds.first()},"groupIds":[${catalog.sizeGroup}]}""",
                )
            assertEquals(HttpStatusCode.Forbidden, attach.status)
            val bulk =
                client.postJson(
                    "/api/product-choice-groups/bulk-category",
                    cashier,
                    """{"categoryId":${catalog.categoryId},"groupIds":[${catalog.sizeGroup}]}""",
                )
            assertEquals(HttpStatusCode.Forbidden, bulk.status)
            val detach = client.delete("/api/product-choice-groups/bulk-category/${catalog.categoryId}/${catalog.sizeGroup}") { bearerAuth(cashier) }
            assertEquals(HttpStatusCode.Forbidden, detach.status)

            assertEquals(HttpStatusCode.Unauthorized, client.get("/api/product-choice-groups").status)
        }
    }
}
