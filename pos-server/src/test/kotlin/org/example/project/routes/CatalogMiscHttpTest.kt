package org.example.project.routes

import io.ktor.client.HttpClient
import io.ktor.client.request.bearerAuth
import io.ktor.client.request.forms.formData
import io.ktor.client.request.forms.submitFormWithBinaryData
import io.ktor.client.request.get
import io.ktor.client.request.post
import io.ktor.client.request.put
import io.ktor.client.request.setBody
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.Headers
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.content.TextContent
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long
import org.example.project.testutils.TestAuthHelper
import org.example.project.testutils.seed.testDbApp
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** HTTP contract of `GET /api/product-categories/sync/{lastSyncTime}`, `POST /api/product-extras/import-csv/{overwrite}` and `PUT /api/pfand-types/{id}`. */
@Tag("testdb")
class CatalogMiscHttpTest {
    private fun seed(db: org.example.project.testutils.seed.TestDbScope) {
        db.seed.admin()
        db.seed.cashier()
        db.seed.shop()
        db.seed.defaultVatRates()
    }

    private suspend fun HttpClient.json(
        put: Boolean,
        path: String,
        token: String,
        json: String,
    ): HttpResponse {
        val body = TextContent(json, ContentType.Application.Json)
        return if (put) {
            put(path) {
                bearerAuth(token)
                setBody(body)
            }
        } else {
            post(path) {
                bearerAuth(token)
                setBody(body)
            }
        }
    }

    private suspend fun HttpClient.importExtras(
        token: String,
        overwrite: Boolean,
        csv: String?,
    ): HttpResponse =
        submitFormWithBinaryData(
            url = "/api/product-extras/import-csv/$overwrite",
            formData =
                formData {
                    if (csv != null) {
                        append(
                            "file",
                            csv.toByteArray(),
                            Headers.build {
                                append(HttpHeaders.ContentType, "text/csv")
                                append(HttpHeaders.ContentDisposition, "filename=\"extras.csv\"")
                            },
                        )
                    }
                },
        ) { bearerAuth(token) }

    @Test
    fun `category sync returns only categories changed after the timestamp`() =
        testDbApp(setupData = { db ->
            seed(db)
            db.seed.category("Pizza")
        }) { client, _ ->
            val token = TestAuthHelper.loginAsCashier(client)

            val all = client.get("/api/product-categories/sync/2000-01-01T00:00:00") { bearerAuth(token) }
            assertEquals(HttpStatusCode.OK, all.status, all.bodyAsText())
            val names =
                Json.parseToJsonElement(all.bodyAsText()).jsonArray.map {
                    it.jsonObject
                        .getValue("name")
                        .jsonPrimitive.content
                }
            assertTrue("Pizza" in names, names.toString())

            val none = client.get("/api/product-categories/sync/2100-01-01T00:00:00") { bearerAuth(token) }
            assertEquals(HttpStatusCode.OK, none.status)
            assertEquals(0, Json.parseToJsonElement(none.bodyAsText()).jsonArray.size)

            assertEquals(HttpStatusCode.BadRequest, client.get("/api/product-categories/sync/yesterday") { bearerAuth(token) }.status)
            assertEquals(HttpStatusCode.Unauthorized, client.get("/api/product-categories/sync/2000-01-01T00:00:00").status)
        }

    @Test
    fun `extras import creates the rows with exact prices and reports the counts`() =
        testDbApp(setupData = ::seed) { client, _ ->
            val token = TestAuthHelper.loginAsAdmin(client)

            val imported = client.importExtras(token, overwrite = false, csv = "name;price\nKaese;0.50\nSpeck;0.80\n")
            assertEquals(HttpStatusCode.OK, imported.status, imported.bodyAsText())
            val result = Json.parseToJsonElement(imported.bodyAsText()).jsonObject
            assertEquals(2, result.getValue("successCount").jsonPrimitive.int)

            val list = client.get("/api/product-extras") { bearerAuth(token) }
            assertEquals(HttpStatusCode.OK, list.status, list.bodyAsText())
            val prices =
                Json.parseToJsonElement(list.bodyAsText()).let { element ->
                    val items = if (element is kotlinx.serialization.json.JsonArray) element else element.jsonObject.getValue("items").jsonArray
                    items.associate {
                        it.jsonObject
                            .getValue("name")
                            .jsonPrimitive.content to
                            it.jsonObject
                                .getValue("price")
                                .jsonPrimitive.content
                    }
                }
            assertEquals("0.50", prices["Kaese"])
            assertEquals("0.80", prices["Speck"])
        }

    @Test
    fun `extras import refuses a request without a file, and needs a token and the catalog-manage capability`() =
        testDbApp(setupData = ::seed) { client, _ ->
            val admin = TestAuthHelper.loginAsAdmin(client)
            val cashier = TestAuthHelper.loginAsCashier(client)

            assertEquals(HttpStatusCode.BadRequest, client.importExtras(admin, overwrite = false, csv = null).status)
            assertEquals(HttpStatusCode.Forbidden, client.importExtras(cashier, overwrite = false, csv = "name;price\nKaese;0.50\n").status)
            assertEquals(HttpStatusCode.Unauthorized, client.post("/api/product-extras/import-csv/false").status)
            val list = client.get("/api/product-extras") { bearerAuth(admin) }
            assertTrue(!list.bodyAsText().contains("Kaese"), "a refused import writes nothing")
        }

    @Test
    fun `pfand type update renames and reprices the tier`() =
        testDbApp(setupData = ::seed) { client, _ ->
            val token = TestAuthHelper.loginAsAdmin(client)
            val created = client.json(false, "/api/pfand-types", token, """{"name":"Einweg 0,25","depositValue":"0.25","vatClass":"A"}""")
            assertEquals(HttpStatusCode.Created, created.status, created.bodyAsText())
            val id =
                Json
                    .parseToJsonElement(created.bodyAsText())
                    .jsonObject
                    .getValue("id")
                    .jsonPrimitive.long

            val updated = client.json(true, "/api/pfand-types/$id", token, """{"name":"Einweg 0,30","depositValue":"0.30","vatClass":"B","isActive":true}""")
            assertEquals(HttpStatusCode.OK, updated.status, updated.bodyAsText())
            val body = Json.parseToJsonElement(updated.bodyAsText()).jsonObject
            assertEquals(id, body.getValue("id").jsonPrimitive.long)
            assertEquals("Einweg 0,30", body.getValue("name").jsonPrimitive.content)
            assertEquals("0.3000", body.getValue("depositValue").jsonPrimitive.content)
            assertEquals("B", body.getValue("vatClass").jsonPrimitive.content)
            assertTrue(body.getValue("isActive").jsonPrimitive.boolean)

            val listed = client.get("/api/pfand-types") { bearerAuth(token) }.bodyAsText()
            assertTrue(listed.contains("Einweg 0,30") && !listed.contains("Einweg 0,25"), listed)
        }

    @Test
    fun `pfand type update refuses bad ids, unknown types, invalid values and a missing capability`() =
        testDbApp(setupData = ::seed) { client, _ ->
            val admin = TestAuthHelper.loginAsAdmin(client)
            val cashier = TestAuthHelper.loginAsCashier(client)
            val created = client.json(false, "/api/pfand-types", admin, """{"name":"Einweg 0,25","depositValue":"0.25","vatClass":"A"}""")
            val id =
                Json
                    .parseToJsonElement(created.bodyAsText())
                    .jsonObject
                    .getValue("id")
                    .jsonPrimitive.long
            val valid = """{"name":"X","depositValue":"0.30","vatClass":"A","isActive":true}"""

            assertEquals(HttpStatusCode.BadRequest, client.json(true, "/api/pfand-types/abc", admin, valid).status)
            assertEquals(HttpStatusCode.NotFound, client.json(true, "/api/pfand-types/999999", admin, valid).status)
            assertEquals(
                HttpStatusCode.BadRequest,
                client.json(true, "/api/pfand-types/$id", admin, """{"name":"","depositValue":"0.30","vatClass":"A"}""").status,
            )
            assertEquals(
                HttpStatusCode.BadRequest,
                client.json(true, "/api/pfand-types/$id", admin, """{"name":"X","depositValue":"0","vatClass":"A"}""").status,
            )
            assertEquals(
                HttpStatusCode.BadRequest,
                client.json(true, "/api/pfand-types/$id", admin, """{"name":"X","depositValue":"0.30","vatClass":"C"}""").status,
            )
            assertEquals(HttpStatusCode.Forbidden, client.json(true, "/api/pfand-types/$id", cashier, valid).status)
            assertEquals(HttpStatusCode.Unauthorized, client.put("/api/pfand-types/$id").status)

            assertTrue(client.get("/api/pfand-types") { bearerAuth(admin) }.bodyAsText().contains("Einweg 0,25"))
        }
}
