package org.example.project.routes

import io.ktor.client.HttpClient
import io.ktor.client.request.bearerAuth
import io.ktor.client.request.get
import io.ktor.client.request.put
import io.ktor.client.request.setBody
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpStatusCode
import io.ktor.http.content.TextContent
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long
import org.example.project.testutils.TestAuthHelper
import org.example.project.testutils.loginAsAuditor
import org.example.project.testutils.seed.testDbApp
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals

/** HTTP contract of `GET` and `PUT /api/v1/config/{shopId}/billing-rules`. */
@Tag("testdb")
class BillingRulesHttpTest {
    private var shopId = 0L

    private suspend fun HttpClient.putRules(
        token: String,
        shop: String,
        json: String,
    ): HttpResponse =
        put("/api/v1/config/$shop/billing-rules") {
            bearerAuth(token)
            setBody(TextContent(json, ContentType.Application.Json))
        }

    private fun flag(text: String) =
        Json
            .parseToJsonElement(text)
            .jsonObject
            .getValue("allowCrossEmployeeBilling")
            .jsonPrimitive.boolean

    @Test
    fun `the rule defaults to off and the update is read back`() =
        testDbApp(setupData = { db ->
            db.seed.admin()
            shopId = db.seed.shop().shopId
        }) { client, _ ->
            val token = TestAuthHelper.loginAsAdmin(client)

            val before = client.get("/api/v1/config/$shopId/billing-rules") { bearerAuth(token) }
            assertEquals(HttpStatusCode.OK, before.status, before.bodyAsText())
            assertEquals(
                shopId,
                Json
                    .parseToJsonElement(before.bodyAsText())
                    .jsonObject
                    .getValue("shopId")
                    .jsonPrimitive.long,
            )
            assertEquals(false, flag(before.bodyAsText()))

            val on = client.putRules(token, shopId.toString(), """{"allowCrossEmployeeBilling":true}""")
            assertEquals(HttpStatusCode.OK, on.status, on.bodyAsText())
            assertEquals(true, flag(on.bodyAsText()))
            assertEquals(true, flag(client.get("/api/v1/config/$shopId/billing-rules") { bearerAuth(token) }.bodyAsText()))

            val off = client.putRules(token, shopId.toString(), """{"allowCrossEmployeeBilling":false}""")
            assertEquals(false, flag(off.bodyAsText()))
            assertEquals(false, flag(client.get("/api/v1/config/$shopId/billing-rules") { bearerAuth(token) }.bodyAsText()))
        }

    @Test
    fun `a malformed shop id is 400`() =
        testDbApp(setupData = { db ->
            db.seed.admin()
            shopId = db.seed.shop().shopId
        }) { client, _ ->
            val token = TestAuthHelper.loginAsAdmin(client)

            assertEquals(HttpStatusCode.BadRequest, client.get("/api/v1/config/abc/billing-rules") { bearerAuth(token) }.status)
            assertEquals(HttpStatusCode.BadRequest, client.putRules(token, "abc", """{"allowCrossEmployeeBilling":true}""").status)
            assertEquals(false, flag(client.get("/api/v1/config/$shopId/billing-rules") { bearerAuth(token) }.bodyAsText()))
        }

    @Test
    fun `an invalid body is 400, not 500`() =
        testDbApp(setupData = { db ->
            db.seed.admin()
            shopId = db.seed.shop().shopId
        }) { client, _ ->
            val token = TestAuthHelper.loginAsAdmin(client)

            val notJson = client.putRules(token, shopId.toString(), "{not json")
            assertEquals(HttpStatusCode.BadRequest, notJson.status, notJson.bodyAsText())
            val wrongType = client.putRules(token, shopId.toString(), """{"allowCrossEmployeeBilling":"maybe"}""")
            assertEquals(HttpStatusCode.BadRequest, wrongType.status, wrongType.bodyAsText())
            assertEquals(false, flag(client.get("/api/v1/config/$shopId/billing-rules") { bearerAuth(token) }.bodyAsText()))
        }

    @Test
    fun `reading needs a token, writing needs the config-write capability`() =
        testDbApp(setupData = { db ->
            db.seed.admin()
            shopId = db.seed.shop().shopId
        }) { client, db ->
            val admin = TestAuthHelper.loginAsAdmin(client)
            val auditor = client.loginAsAuditor(db, admin)

            assertEquals(HttpStatusCode.Unauthorized, client.get("/api/v1/config/$shopId/billing-rules").status)
            assertEquals(HttpStatusCode.OK, client.get("/api/v1/config/$shopId/billing-rules") { bearerAuth(auditor) }.status)
            assertEquals(HttpStatusCode.Forbidden, client.putRules(auditor, shopId.toString(), """{"allowCrossEmployeeBilling":true}""").status)
            assertEquals(false, flag(client.get("/api/v1/config/$shopId/billing-rules") { bearerAuth(admin) }.bodyAsText()))
        }
}
