package org.example.project.routes

import io.ktor.client.HttpClient
import io.ktor.client.request.bearerAuth
import io.ktor.client.request.forms.formData
import io.ktor.client.request.forms.submitFormWithBinaryData
import io.ktor.client.request.get
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsBytes
import io.ktor.client.statement.bodyAsText
import io.ktor.http.Headers
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.server.testing.ApplicationTestBuilder
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.example.project.core.config.IShopConfigurationManager
import org.example.project.core.config.ShopConfigurationManager
import org.example.project.testutils.TestAuthHelper
import org.example.project.testutils.seed.TestDbScope
import org.example.project.testutils.seed.testDbApp
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import org.koin.dsl.module
import java.awt.image.BufferedImage
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.file.Files
import javax.imageio.ImageIO
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * HTTP contract of `GET /api/products/by-number/{productNumber}`, `GET /api/products/sync/{lastSyncTime}`,
 * `GET /api/products/favourites`, `POST /api/products/upload-image` and `GET /api/products/images/{filename}`.
 * The document storage path is a temporary directory bound through a Koin override of the configuration manager, so
 * no upload touches a real installation's files.
 */
@Tag("testdb")
class ProductCatalogHttpTest {
    private val root: File = Files.createTempDirectory("product-catalog-http-test").toFile()

    @AfterEach
    fun tearDown() {
        root.deleteRecursively()
    }

    private val storageOverride =
        module {
            single<IShopConfigurationManager> {
                object : IShopConfigurationManager by ShopConfigurationManager {
                    override suspend fun getDocumentStoragePath(): String = root.absolutePath
                }
            }
        }

    private fun app(block: suspend ApplicationTestBuilder.(HttpClient, TestDbScope) -> Unit) =
        testDbApp(
            setupData = { db ->
                db.seed.admin()
                db.seed.cashier()
                db.seed.shop()
                db.seed.defaultVatRates()
                val category = db.seed.category("Pizza")
                db.seed.product(category.id, name = "Margherita", productNumber = "P1")
            },
            overrides = listOf(storageOverride),
            block = block,
        )

    private fun png(): ByteArray {
        val image = BufferedImage(40, 30, BufferedImage.TYPE_INT_RGB)
        val out = ByteArrayOutputStream()
        ImageIO.write(image, "png", out)
        return out.toByteArray()
    }

    private suspend fun HttpClient.upload(
        token: String,
        fileName: String?,
        bytes: ByteArray?,
    ): HttpResponse =
        submitFormWithBinaryData(
            url = "/api/products/upload-image",
            formData =
                formData {
                    if (bytes != null && fileName != null) {
                        append(
                            "image",
                            bytes,
                            Headers.build {
                                append(HttpHeaders.ContentDisposition, "filename=\"$fileName\"")
                            },
                        )
                    }
                },
        ) { bearerAuth(token) }

    @Test
    fun `by-number finds the product, and an unknown number is 404`() =
        app { client, _ ->
            val token = TestAuthHelper.loginAsCashier(client)

            val found = client.get("/api/products/by-number/P1") { bearerAuth(token) }
            assertEquals(HttpStatusCode.OK, found.status, found.bodyAsText())
            val product = Json.parseToJsonElement(found.bodyAsText()).jsonObject
            assertEquals("P1", product.getValue("productNumber").jsonPrimitive.content)
            assertEquals("Margherita", product.getValue("name").jsonPrimitive.content)
            assertEquals("Pizza", product.getValue("categoryName").jsonPrimitive.content)

            assertEquals(HttpStatusCode.NotFound, client.get("/api/products/by-number/NOPE") { bearerAuth(token) }.status)
            assertEquals(HttpStatusCode.Unauthorized, client.get("/api/products/by-number/P1").status)
        }

    @Test
    fun `sync returns only products changed after the timestamp`() =
        app { client, _ ->
            val token = TestAuthHelper.loginAsCashier(client)

            val all = client.get("/api/products/sync/2000-01-01T00:00:00") { bearerAuth(token) }
            assertEquals(HttpStatusCode.OK, all.status, all.bodyAsText())
            assertEquals(
                listOf("P1"),
                Json.parseToJsonElement(all.bodyAsText()).jsonArray.map {
                    it.jsonObject
                        .getValue("productNumber")
                        .jsonPrimitive.content
                },
            )

            val none = client.get("/api/products/sync/2100-01-01T00:00:00") { bearerAuth(token) }
            assertEquals(HttpStatusCode.OK, none.status)
            assertEquals(0, Json.parseToJsonElement(none.bodyAsText()).jsonArray.size)

            assertEquals(HttpStatusCode.BadRequest, client.get("/api/products/sync/yesterday") { bearerAuth(token) }.status)
            assertEquals(HttpStatusCode.Unauthorized, client.get("/api/products/sync/2000-01-01T00:00:00").status)
        }

    @Test
    fun `favourites answers the requested window and needs a token`() =
        app { client, _ ->
            val token = TestAuthHelper.loginAsCashier(client)

            val defaults = client.get("/api/products/favourites") { bearerAuth(token) }
            assertEquals(HttpStatusCode.OK, defaults.status, defaults.bodyAsText())
            val body = Json.parseToJsonElement(defaults.bodyAsText()).jsonObject
            assertEquals(30, body.getValue("periodDays").jsonPrimitive.int)
            assertEquals(0, body.getValue("products").jsonArray.size)

            val narrowed = Json.parseToJsonElement(client.get("/api/products/favourites?periodDays=7&limit=5") { bearerAuth(token) }.bodyAsText()).jsonObject
            assertEquals(7, narrowed.getValue("periodDays").jsonPrimitive.int)

            assertEquals(HttpStatusCode.Unauthorized, client.get("/api/products/favourites").status)
        }

    @Test
    fun `an uploaded image is re-compressed to JPEG, stored under the storage path and served without a token`() =
        app { client, _ ->
            val admin = TestAuthHelper.loginAsAdmin(client)

            val response = client.upload(admin, "pizza.png", png())
            assertEquals(HttpStatusCode.OK, response.status, response.bodyAsText())
            val url =
                Json
                    .parseToJsonElement(response.bodyAsText())
                    .jsonObject
                    .getValue("imageUrl")
                    .jsonPrimitive.content
            assertTrue(url.startsWith("api/products/images/") && url.endsWith(".jpg"), url)
            val name = url.substringAfterLast('/')
            val stored = File(File(root, "product-images"), name)
            assertTrue(stored.isFile, "the image is written under the temporary storage path")

            val served = client.get("/api/products/images/$name")
            assertEquals(HttpStatusCode.OK, served.status)
            val bytes = served.bodyAsBytes()
            assertContentEquals(stored.readBytes(), bytes)
            assertEquals(0xFF.toByte(), bytes[0], "JPEG magic")
            assertEquals(0xD8.toByte(), bytes[1], "JPEG magic")
        }

    @Test
    fun `upload refuses a missing file, a foreign extension, an oversize file and an unreadable image`() =
        app { client, _ ->
            val admin = TestAuthHelper.loginAsAdmin(client)

            assertEquals(HttpStatusCode.BadRequest, client.upload(admin, null, null).status)
            assertEquals(HttpStatusCode.UnsupportedMediaType, client.upload(admin, "anim.gif", png()).status)
            assertEquals(HttpStatusCode.PayloadTooLarge, client.upload(admin, "huge.png", ByteArray(10 * 1024 * 1024 + 1)).status)
            val garbage = client.upload(admin, "broken.png", "not an image".toByteArray())
            assertEquals(HttpStatusCode.InternalServerError, garbage.status, garbage.bodyAsText())
            assertTrue(!File(root, "product-images").exists() || File(root, "product-images").list().isNullOrEmpty(), "nothing stored for a refused upload")
        }

    @Test
    fun `image download refuses traversal and answers 404 for an unknown file`() =
        app { client, _ ->
            assertEquals(HttpStatusCode.NotFound, client.get("/api/products/images/missing.jpg").status)
            assertEquals(HttpStatusCode.BadRequest, client.get("/api/products/images/a..b.jpg").status)
            assertEquals(HttpStatusCode.BadRequest, client.get("/api/products/images/..%2Fsecret.jpg").status)
        }

    @Test
    fun `upload needs a token and the catalog-manage capability`() =
        app { client, _ ->
            val cashier = TestAuthHelper.loginAsCashier(client)

            assertEquals(HttpStatusCode.Unauthorized, client.upload("", "pizza.png", png()).status)
            assertEquals(HttpStatusCode.Forbidden, client.upload(cashier, "pizza.png", png()).status)
        }
}
