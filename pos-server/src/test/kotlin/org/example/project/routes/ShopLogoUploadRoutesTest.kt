package org.example.project.routes

import io.ktor.client.request.bearerAuth
import io.ktor.client.request.forms.MultiPartFormDataContent
import io.ktor.client.request.forms.formData
import io.ktor.client.request.get
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsBytes
import io.ktor.client.statement.bodyAsText
import io.ktor.http.Headers
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import org.example.project.features.setup.database.tables.ConfigKey
import org.example.project.testutils.TestAuthHelper
import org.example.project.testutils.seed.TestDbScope
import org.example.project.testutils.seed.accounting.datevSetting
import org.example.project.testutils.seed.firstShop
import org.example.project.testutils.seed.testDbApp
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import java.awt.image.BufferedImage
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.file.Files
import javax.imageio.ImageIO
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * HTTP contract of `POST /api/shop-info/upload-logo`. The document storage path is pointed at a temp directory the
 * test owns (and reset afterwards, because the configuration cache is process-wide), so no logo lands in the real
 * document folder.
 */
@Tag("testdb")
class ShopLogoUploadRoutesTest {
    private fun png(): ByteArray {
        val image = BufferedImage(40, 20, BufferedImage.TYPE_INT_RGB)
        val out = ByteArrayOutputStream()
        ImageIO.write(image, "png", out)
        return out.toByteArray()
    }

    private fun TestDbScope.storeLogosIn(path: String) =
        seed.datevSetting(seed.firstShop().shopId, ConfigKey.DOCUMENT_STORAGE_CONFIG, buildJsonObject { put("path", path) })

    private fun multipart(
        fileName: String?,
        bytes: ByteArray,
    ) = MultiPartFormDataContent(
        formData {
            if (fileName == null) {
                append("note", "no file here")
            } else {
                append("file", bytes, Headers.build { append(HttpHeaders.ContentDisposition, "filename=\"$fileName\"") })
            }
        },
    )

    @Test
    fun `an administrator uploads a logo, it is stored as a JPEG under the storage path and served publicly`() {
        val storage = Files.createTempDirectory("logo-storage").toFile()
        try {
            testDbApp(setupData = { db ->
                db.seed.shop()
                db.seed.admin()
                db.storeLogosIn(storage.absolutePath)
            }) { client, db ->
                try {
                    val token = TestAuthHelper.loginAsAdmin(client)

                    val res =
                        client.post("/api/shop-info/upload-logo") {
                            bearerAuth(token)
                            setBody(multipart("logo.png", png()))
                        }

                    assertEquals(HttpStatusCode.OK, res.status, res.bodyAsText())
                    val logoUrl =
                        Json
                            .parseToJsonElement(res.bodyAsText())
                            .jsonObject
                            .getValue("logoUrl")
                            .jsonPrimitive.content
                    assertTrue(logoUrl.startsWith("api/shop-info/logo/") && logoUrl.endsWith(".jpg"), logoUrl)
                    val stored = File(storage, "shop-logos").listFiles().orEmpty().toList()
                    assertEquals(1, stored.size, "exactly one logo file in the temp storage: $stored")
                    assertEquals(logoUrl.substringAfterLast('/'), stored.single().name)

                    val served = client.get("/$logoUrl")
                    assertEquals(HttpStatusCode.OK, served.status)
                    assertEquals(stored.single().length(), served.bodyAsBytes().size.toLong())
                } finally {
                    db.storeLogosIn("")
                }
            }
        } finally {
            storage.deleteRecursively()
        }
    }

    @Test
    fun `a request without a file part is 400, a wrong extension 415 and an oversized file 413, none stores anything`() {
        val storage = Files.createTempDirectory("logo-storage").toFile()
        try {
            testDbApp(setupData = { db ->
                db.seed.shop()
                db.seed.admin()
                db.storeLogosIn(storage.absolutePath)
            }) { client, db ->
                try {
                    val token = TestAuthHelper.loginAsAdmin(client)

                    suspend fun post(content: MultiPartFormDataContent) =
                        client.post("/api/shop-info/upload-logo") {
                            bearerAuth(token)
                            setBody(content)
                        }

                    assertEquals(HttpStatusCode.BadRequest, post(multipart(null, ByteArray(0))).status)
                    assertEquals(HttpStatusCode.UnsupportedMediaType, post(multipart("logo.gif", png())).status)
                    assertEquals(HttpStatusCode.PayloadTooLarge, post(multipart("big.png", ByteArray(10 * 1024 * 1024 + 1))).status)
                    assertEquals(emptyList(), File(storage, "shop-logos").listFiles().orEmpty().toList())
                } finally {
                    db.storeLogosIn("")
                }
            }
        } finally {
            storage.deleteRecursively()
        }
    }

    @Test
    fun `a file that is not an image is 500 per the route contract and stores nothing`() {
        val storage = Files.createTempDirectory("logo-storage").toFile()
        try {
            testDbApp(setupData = { db ->
                db.seed.shop()
                db.seed.admin()
                db.storeLogosIn(storage.absolutePath)
            }) { client, db ->
                try {
                    val token = TestAuthHelper.loginAsAdmin(client)
                    val res =
                        client.post("/api/shop-info/upload-logo") {
                            bearerAuth(token)
                            setBody(multipart("fake.png", "this is not an image".toByteArray()))
                        }
                    assertEquals(HttpStatusCode.InternalServerError, res.status, res.bodyAsText())
                    assertEquals(emptyList(), File(storage, "shop-logos").listFiles().orEmpty().toList())
                } finally {
                    db.storeLogosIn("")
                }
            }
        } finally {
            storage.deleteRecursively()
        }
    }

    @Test
    fun `only an administrator may upload`() =
        testDbApp(setupData = {
            it.seed.shop()
            it.seed.manager()
        }) { client, _ ->
            assertEquals(HttpStatusCode.Unauthorized, client.post("/api/shop-info/upload-logo").status)
            val manager = TestAuthHelper.loginAsManager(client)
            val res =
                client.post("/api/shop-info/upload-logo") {
                    bearerAuth(manager)
                    setBody(multipart("logo.png", png()))
                }
            assertEquals(HttpStatusCode.Forbidden, res.status)
        }
}
