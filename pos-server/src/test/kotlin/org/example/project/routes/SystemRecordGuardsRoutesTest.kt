package org.example.project.routes

import io.ktor.client.request.*
import io.ktor.client.request.forms.*
import io.ktor.client.statement.*
import io.ktor.http.*
import io.ktor.http.content.*
import org.example.project.core.domain.constants.WellKnownLocationTypes
import org.example.project.core.domain.enums.product.ProductType
import org.example.project.core.utils.SystemRecords
import org.example.project.testutils.TestAuthHelper
import org.example.project.testutils.seed.TestDbScope
import org.example.project.testutils.seed.createProduct
import org.example.project.testutils.seed.testDbApp
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * The records the system depends on (PFAND/VOUCHER categories, the voucher article, the virtual
 * Gutschein/Schnellverkauf location types, the VOUCHER table) refuse update and delete with 409
 * `SYSTEM_RECORD_PROTECTED` (CLAUDE.md rule 8, server half); ordinary records stay editable.
 */
@DisplayName("System record guards")
@Tag("testdb")
class SystemRecordGuardsRoutesTest {
    private fun json(body: String) = TextContent(body, ContentType.Application.Json)

    private suspend fun assertProtected(response: HttpResponse) {
        assertEquals(HttpStatusCode.Conflict, response.status)
        assertTrue(response.bodyAsText().contains("SYSTEM_RECORD_PROTECTED"))
    }

    private fun categoryBody(
        name: String,
        isActive: Boolean = true,
    ) = """{"name":"$name","description":null,"isActive":$isActive}"""

    private fun productBody(
        categoryId: Int,
        type: String,
    ) = """{"productNumber":"P1","name":"Renamed","description":null,"price":"1.00","categoryId":$categoryId,"productType":"$type","isActive":true}"""

    @Test
    fun `PFAND and VOUCHER categories refuse rename deactivate and delete`() =
        testDbApp(
            setupData = { db ->
                db.seed.admin()
                db.seed.category(SystemRecords.PFAND_CATEGORY_NAME)
                db.seed.category(SystemRecords.VOUCHER_CATEGORY_NAME)
            },
        ) { client, db ->
            val token = TestAuthHelper.loginAsAdmin(client)
            val pfandId = categoryId(db, SystemRecords.PFAND_CATEGORY_NAME)
            val voucherId = categoryId(db, SystemRecords.VOUCHER_CATEGORY_NAME)
            for (id in listOf(pfandId, voucherId)) {
                assertProtected(
                    client.put("/api/product-categories/$id") {
                        bearerAuth(token)
                        setBody(json(categoryBody("Renamed")))
                    },
                )
                assertProtected(
                    client.put("/api/product-categories/$id") {
                        bearerAuth(token)
                        setBody(json(categoryBody(if (id == pfandId) "PFAND" else "VOUCHER", isActive = false)))
                    },
                )
                assertProtected(client.delete("/api/product-categories/$id") { bearerAuth(token) })
            }
        }

    @Test
    fun `an ordinary category stays editable and deletable`() =
        testDbApp(
            setupData = { db ->
                db.seed.admin()
                db.seed.category("Desserts")
            },
        ) { client, db ->
            val token = TestAuthHelper.loginAsAdmin(client)
            val id = categoryId(db, "Desserts")
            val updated =
                client.put("/api/product-categories/$id") {
                    bearerAuth(token)
                    setBody(json(categoryBody("Sweets")))
                }
            assertEquals(HttpStatusCode.OK, updated.status, updated.bodyAsText())
            val deleted = client.delete("/api/product-categories/$id") { bearerAuth(token) }
            assertTrue(deleted.status.isSuccess(), deleted.bodyAsText())
        }

    @Test
    fun `an unknown category id still answers 404`() =
        testDbApp(setupData = { db -> db.seed.admin() }) { client, db ->
            val token = TestAuthHelper.loginAsAdmin(client)
            val response =
                client.put("/api/product-categories/99999") {
                    bearerAuth(token)
                    setBody(json(categoryBody("X")))
                }
            assertEquals(HttpStatusCode.NotFound, response.status)
        }

    @Test
    fun `the voucher product refuses update and delete while an ordinary product does not`() =
        testDbApp(
            setupData = { db ->
                db.seed.admin()
                db.seed.shop()
                db.seed.defaultVatRates()
                val voucherCategory = db.seed.category(SystemRecords.VOUCHER_CATEGORY_NAME)
                db.seed.createProduct(voucherCategory.id, "Voucher", "VOU", productType = ProductType.VOUCHER)
                val food = db.seed.category("Food")
                db.seed.createProduct(food.id, "Soup", "SOUP", productType = ProductType.FOOD)
            },
        ) { client, db ->
            val token = TestAuthHelper.loginAsAdmin(client)
            val voucherCat = categoryId(db, SystemRecords.VOUCHER_CATEGORY_NAME)
            val foodCat = categoryId(db, "Food")
            val voucherId = productId(db, "VOU")
            val soupId = productId(db, "SOUP")

            assertProtected(
                client.put("/api/products/$voucherId") {
                    bearerAuth(token)
                    setBody(json(productBody(voucherCat, "VOUCHER")))
                },
            )
            assertProtected(client.delete("/api/products/$voucherId") { bearerAuth(token) })

            val updated =
                client.put("/api/products/$soupId") {
                    bearerAuth(token)
                    setBody(json(productBody(foodCat, "FOOD")))
                }
            assertEquals(HttpStatusCode.OK, updated.status, updated.bodyAsText())
            val deleted = client.delete("/api/products/$soupId") { bearerAuth(token) }
            assertTrue(deleted.status.isSuccess(), deleted.bodyAsText())
        }

    @Test
    fun `the virtual location types refuse update and delete and report isSystem`() =
        testDbApp(setupData = { db ->
            db.seed.admin()
            Unit // boot defaults seed the location types
        }) { client, db ->
            val token = TestAuthHelper.loginAsAdmin(client)
            for (id in listOf(WellKnownLocationTypes.VOUCHER, WellKnownLocationTypes.QUICK_SALE)) {
                val read = client.get("/api/location-types/$id") { bearerAuth(token) }.bodyAsText()
                assertTrue(read.contains("\"isSystem\":true"), read)
                assertProtected(
                    client.put("/api/location-types/$id") {
                        bearerAuth(token)
                        setBody(json("""{"englishName":"Renamed"}"""))
                    },
                )
                assertProtected(client.delete("/api/location-types/$id") { bearerAuth(token) })
            }
        }

    @Test
    fun `a user-created virtual location type stays editable and deletable`() =
        testDbApp(setupData = { db ->
            db.seed.admin()
            Unit // boot defaults seed the location types
        }) { client, db ->
            val token = TestAuthHelper.loginAsAdmin(client)
            val created =
                client.post("/api/location-types") {
                    bearerAuth(token)
                    setBody(json("""{"name":"Lieferdienst","englishName":"Delivery","chineseName":"配送","isVirtual":true}"""))
                }
            assertEquals(HttpStatusCode.Created, created.status, created.bodyAsText())
            val body = created.bodyAsText()
            assertTrue(body.contains("\"isSystem\":false"), body)
            val id = Regex("\"id\":\\s*(\\d+)").find(body)!!.groupValues[1]
            val updated =
                client.put("/api/location-types/$id") {
                    bearerAuth(token)
                    setBody(json("""{"englishName":"Courier"}"""))
                }
            assertEquals(HttpStatusCode.OK, updated.status, updated.bodyAsText())
            val deleted = client.delete("/api/location-types/$id") { bearerAuth(token) }
            assertTrue(deleted.status.isSuccess(), deleted.bodyAsText())
        }

    @Test
    fun `the system VOUCHER table refuses update and delete while an ordinary table does not`() =
        testDbApp(setupData = { db ->
            db.seed.admin()
            // The system flag is written by the row builder: no repository creates a system table.
            val voucher = db.seed.table(SystemRecords.VOUCHER_TABLE_NUMBER, null, WellKnownLocationTypes.VOUCHER)
            db.seed.rows.update("r_table", mapOf("is_system" to true), mapOf("table_id" to voucher.id))
            db.seed.table("T9", 4)
        }) { client, db ->
            val token = TestAuthHelper.loginAsAdmin(client)
            val voucherTable = tableId(db, SystemRecords.VOUCHER_TABLE_NUMBER)
            val ordinary = tableId(db, "T9")

            val read = client.get("/api/tables/$voucherTable") { bearerAuth(token) }.bodyAsText()
            assertTrue(read.contains("\"isSystem\":true"), read)
            assertProtected(
                client.put("/api/tables/$voucherTable") {
                    bearerAuth(token)
                    setBody(json("""{"seats":8}"""))
                },
            )
            assertProtected(client.delete("/api/tables/$voucherTable") { bearerAuth(token) })

            val updated =
                client.put("/api/tables/$ordinary") {
                    bearerAuth(token)
                    setBody(json("""{"seats":8}"""))
                }
            assertEquals(HttpStatusCode.OK, updated.status, updated.bodyAsText())
            val deleted = client.delete("/api/tables/$ordinary") { bearerAuth(token) }
            assertTrue(deleted.status.isSuccess(), deleted.bodyAsText())
        }

    @Test
    fun `creating a Pfand type still provisions the PFAND category the guard then protects`() =
        testDbApp(
            setupData = { db ->
                db.seed.admin()
                db.seed.shop()
                db.seed.defaultVatRates()
            },
        ) { client, db ->
            val token = TestAuthHelper.loginAsAdmin(client)
            val created =
                client.post("/api/pfand-types") {
                    bearerAuth(token)
                    setBody(json("""{"name":"Einweg 0,25","depositValue":"0.25","vatClass":"A"}"""))
                }
            assertTrue(created.status.isSuccess(), created.bodyAsText())
            val pfandId = categoryId(db, SystemRecords.PFAND_CATEGORY_NAME)
            assertProtected(client.delete("/api/product-categories/$pfandId") { bearerAuth(token) })
        }

    private suspend fun importCsv(
        client: io.ktor.client.HttpClient,
        token: String,
        path: String,
        csv: String,
    ): String {
        val response =
            client.submitFormWithBinaryData(
                url = path,
                formData =
                    formData {
                        append(
                            "file",
                            csv.toByteArray(),
                            Headers.build {
                                append(HttpHeaders.ContentType, "text/csv")
                                append(HttpHeaders.ContentDisposition, "filename=\"import.csv\"")
                            },
                        )
                    },
            ) { bearerAuth(token) }
        assertEquals(HttpStatusCode.OK, response.status)
        return response.bodyAsText()
    }

    @Test
    fun `a category CSV import with overwrite skips system categories but updates ordinary ones`() =
        testDbApp(
            setupData = { db ->
                db.seed.admin()
                db.seed.category(SystemRecords.PFAND_CATEGORY_NAME)
                db.seed.category("Desserts")
            },
        ) { client, db ->
            val token = TestAuthHelper.loginAsAdmin(client)
            val pfandId = categoryId(db, SystemRecords.PFAND_CATEGORY_NAME)
            val dessertId = categoryId(db, "Desserts")
            val body =
                importCsv(
                    client,
                    token,
                    "/api/product-categories/import-csv/true",
                    "id;name;is_active\n$pfandId;Hacked;false\n$dessertId;Sweets;true\n",
                )
            assertTrue(body.contains("\"skippedCount\":1"), body)
            assertTrue(body.contains("\"successCount\":1"), body)
            assertEquals(SystemRecords.PFAND_CATEGORY_NAME, categoryName(db, pfandId))
            assertEquals("Sweets", categoryName(db, dessertId))
        }

    @Test
    fun `a product CSV import with overwrite skips the voucher article but updates ordinary products`() =
        testDbApp(
            setupData = { db ->
                db.seed.admin()
                db.seed.shop()
                db.seed.defaultVatRates()
                val voucherCategory = db.seed.category(SystemRecords.VOUCHER_CATEGORY_NAME)
                db.seed.createProduct(voucherCategory.id, "Voucher", "VOU", productType = ProductType.VOUCHER)
                val food = db.seed.category("Food")
                db.seed.createProduct(food.id, "Soup", "SOUP", productType = ProductType.FOOD)
            },
        ) { client, db ->
            val token = TestAuthHelper.loginAsAdmin(client)
            val voucherCat = categoryId(db, SystemRecords.VOUCHER_CATEGORY_NAME)
            val foodCat = categoryId(db, "Food")
            val voucherId = productId(db, "VOU")
            val soupId = productId(db, "SOUP")
            val body =
                importCsv(
                    client,
                    token,
                    "/api/products/import-csv/true",
                    "id;product_number;name;price;category_id;product_type\n" +
                        "$voucherId;VOU;Hacked;1.00;$voucherCat;FOOD\n" +
                        "$soupId;SOUP;Stew;2.00;$foodCat;FOOD\n",
                )
            assertTrue(body.contains("\"skippedCount\":1"), body)
            assertTrue(body.contains("\"successCount\":1"), body)
            assertEquals("Voucher", productName(db, voucherId))
            assertEquals("Stew", productName(db, soupId))
        }

    @Test
    fun `reordering refuses a system category and reports it as failed`() =
        testDbApp(
            setupData = { db ->
                db.seed.admin()
                db.seed.category(SystemRecords.VOUCHER_CATEGORY_NAME)
                db.seed.category("Desserts")
            },
        ) { client, db ->
            val token = TestAuthHelper.loginAsAdmin(client)
            val id = categoryId(db, SystemRecords.VOUCHER_CATEGORY_NAME)
            val ordinary =
                client.put("/api/product-categories/positions") {
                    bearerAuth(token)
                    setBody(json("""[{"categoryId":${categoryId(db, "Desserts")},"sortOrder":2.0}]"""))
                }
            assertEquals(HttpStatusCode.OK, ordinary.status, ordinary.bodyAsText())
            val response =
                client.put("/api/product-categories/positions") {
                    bearerAuth(token)
                    setBody(json("""[{"categoryId":$id,"sortOrder":1.0}]"""))
                }
            assertEquals(HttpStatusCode.BadRequest, response.status, response.bodyAsText())
        }

    private fun categoryName(
        db: TestDbScope,
        id: Int,
    ): String = db.sql.string("SELECT name FROM product_category WHERE id = ?", id)!!

    private fun productName(
        db: TestDbScope,
        id: Long,
    ): String = db.sql.string("SELECT name FROM product WHERE id = ?", id)!!

    private fun categoryId(
        db: TestDbScope,
        name: String,
    ): Int = db.sql.long("SELECT min(id) FROM product_category WHERE name = ?", name).toInt()

    private fun productId(
        db: TestDbScope,
        number: String,
    ): Long = db.seed.productByNumber(number).id

    private fun tableId(
        db: TestDbScope,
        number: String,
    ): Long = db.seed.tableByNumber(number).id
}
