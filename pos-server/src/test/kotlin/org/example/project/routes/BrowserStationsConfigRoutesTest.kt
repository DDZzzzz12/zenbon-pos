package org.example.project.routes

import io.ktor.client.HttpClient
import io.ktor.client.request.bearerAuth
import io.ktor.client.request.get
import io.ktor.client.request.put
import io.ktor.client.request.setBody
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsText
import io.ktor.content.TextContent
import io.ktor.http.ContentType
import io.ktor.http.HttpStatusCode
import org.example.project.core.config.ShopConfigurationManager
import org.example.project.core.domain.dto.setup.ShopConfigurationDto
import org.example.project.core.domain.enums.terminal.TerminalRole
import org.example.project.core.error.ProblemDetail
import org.example.project.testutils.TestAuthHelper
import org.example.project.testutils.seed.TestDbScope
import org.example.project.testutils.seed.firstShop
import org.example.project.testutils.seed.fiscal.transactionAuditRows
import org.example.project.testutils.seed.platform.setBrowserStationRoles
import org.example.project.testutils.seed.testDbApp
import org.example.project.testutils.testJson
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals

/**
 * The `browser_stations` shop setting: which terminal roles may run as a browser station.
 * Off by default; only CASHIER and ORDER_STATION can be enabled.
 */
@Tag("testdb")
class BrowserStationsConfigRoutesTest {
    private fun seed(db: TestDbScope) {
        db.seed.admin()
        db.seed.cashier()
        db.seed.shop()
    }

    private fun shopId(db: TestDbScope): Long = db.seed.firstShop().shopId

    private suspend fun HttpClient.putRoles(
        db: TestDbScope,
        token: String,
        body: String,
    ): HttpResponse =
        put("/api/v1/config/${shopId(db)}/browser-stations") {
            bearerAuth(token)
            setBody(TextContent(body, ContentType.Application.Json))
        }

    @Test
    fun `default is no roles`() =
        testDbApp(setupData = { db -> seed(db) }) { client, db ->
            db.seed.setBrowserStationRoles(emptySet())
            val token = TestAuthHelper.loginAsAdmin(client)

            val response = client.get("/api/v1/config/${shopId(db)}/browser-stations") { bearerAuth(token) }

            assertEquals(HttpStatusCode.OK, response.status, response.bodyAsText())
            val dto = testJson.decodeFromString(ShopConfigurationDto.BrowserStationsResponseDto.serializer(), response.bodyAsText())
            assertEquals(emptyList(), dto.roles)
        }

    @Test
    fun `PUT stores roles and the manager sees them`() =
        testDbApp(setupData = { db -> seed(db) }) { client, db ->
            db.seed.setBrowserStationRoles(emptySet())
            val token = TestAuthHelper.loginAsAdmin(client)

            val response = client.putRoles(db, token, """{"roles":["CASHIER"]}""")

            assertEquals(HttpStatusCode.OK, response.status, response.bodyAsText())
            assertEquals(setOf(TerminalRole.CASHIER), ShopConfigurationManager.getBrowserStationRoles())
            val read = client.get("/api/v1/config/${shopId(db)}/browser-stations") { bearerAuth(token) }
            val dto = testJson.decodeFromString(ShopConfigurationDto.BrowserStationsResponseDto.serializer(), read.bodyAsText())
            assertEquals(listOf("CASHIER"), dto.roles)
        }

    @Test
    fun `KITCHEN is rejected with 400 VALIDATION_FAILED and stores nothing`() =
        testDbApp(setupData = { db -> seed(db) }) { client, db ->
            db.seed.setBrowserStationRoles(emptySet())
            val token = TestAuthHelper.loginAsAdmin(client)

            val response = client.putRoles(db, token, """{"roles":["KITCHEN"]}""")

            assertEquals(HttpStatusCode.BadRequest, response.status, response.bodyAsText())
            val problem = testJson.decodeFromString(ProblemDetail.serializer(), response.bodyAsText())
            assertEquals("VALIDATION_FAILED", problem.code)
            assertEquals(emptySet(), ShopConfigurationManager.getBrowserStationRoles())
        }

    @Test
    fun `a cashier cannot write`() =
        testDbApp(setupData = { db -> seed(db) }) { client, db ->
            db.seed.setBrowserStationRoles(emptySet())
            val token = TestAuthHelper.loginAsCashier(client)

            val response = client.putRoles(db, token, """{"roles":["CASHIER"]}""")

            assertEquals(HttpStatusCode.Forbidden, response.status, response.bodyAsText())
            assertEquals(emptySet(), ShopConfigurationManager.getBrowserStationRoles())
        }

    @Test
    fun `a write is audited`() =
        testDbApp(setupData = { db -> seed(db) }) { client, db ->
            db.seed.setBrowserStationRoles(emptySet())
            val token = TestAuthHelper.loginAsAdmin(client)

            val response = client.putRoles(db, token, """{"roles":["CASHIER","ORDER_STATION"]}""")

            assertEquals(HttpStatusCode.OK, response.status, response.bodyAsText())
            val rows = db.transactionAuditRows().filter { it.operation == "UPDATE_BROWSER_STATIONS" }
            assertEquals(1, rows.size)
            assertEquals(setOf(TerminalRole.CASHIER, TerminalRole.ORDER_STATION), ShopConfigurationManager.getBrowserStationRoles())
        }
}
